package com.hcyoni.vpn.ssh

import com.hcyoni.vpn.model.LogLevel
import com.jcraft.jsch.ChannelDirectTCPIP
import com.jcraft.jsch.Session
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.SocketAddress
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class BadVpnUdpgwClient(
    private val sessionProvider: () -> Session?,
    private val udpgwPort: Int,
    private val onBytesTx: (Long) -> Unit,
    private val onBytesRx: (Long) -> Unit,
    private val onLog: (String, LogLevel) -> Unit
) {
    private data class FlowKey(
        val clientAddr: SocketAddress,
        val dstIpKey: String,
        val dstPort: Int
    )

    private data class FlowEntry(
        val key: FlowKey,
        val conid: Int,
        val atyp: Int,
        val udpSocket: DatagramSocket,
        val clientAddr: SocketAddress,
        val socksAddrHeader: ByteArray,
        val needsRebind: AtomicBoolean,
        val lastUsedMs: AtomicLong = AtomicLong(System.currentTimeMillis())
    )

    private val lock = Any()
    private val threadCounter = AtomicInteger(0)
    private val workerExecutor = Executors.newFixedThreadPool(
        6,
        ThreadFactory { r ->
            Thread(r, "HCYoni-UDPGW-${threadCounter.incrementAndGet()}").apply {
                isDaemon = true
            }
        }
    )
    private val sendQueue = ArrayBlockingQueue<ByteArray>(512)

    private val flowsByConId = ConcurrentHashMap<Int, FlowEntry>()
    private val conidByKey = ConcurrentHashMap<FlowKey, Int>()
    private val freeConIds = ConcurrentLinkedDeque<Int>()
    private val nextConId = AtomicInteger(1)

    @Volatile
    private var closed = false
    @Volatile
    private var channel: ChannelDirectTCPIP? = null
    @Volatile
    private var outputStream: OutputStream? = null

    private val senderStarted = AtomicBoolean(false)
    private val loggedConnected = AtomicBoolean(false)
    private val loggedFirstReply = AtomicBoolean(false)
    private val lastFailureMs = AtomicLong(0L)
    private val connectFailureStreak = AtomicInteger(0)

    fun prewarmAsync() {
        startSenderLoopOnce()
        try {
            workerExecutor.execute {
                if (!closed) {
                    ensureConnected(silentIfFail = true)
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun sendUdpPacket(
        udpSocket: DatagramSocket,
        clientAddr: SocketAddress,
        atyp: Int,
        dstAddress: InetAddress,
        dstPort: Int,
        socksAddrHeader: ByteArray,
        payload: ByteArray
    ) {
        if (closed || payload.isEmpty()) return
        startSenderLoopOnce()

        val ipKey = dstAddress.hostAddress ?: return
        val key = FlowKey(clientAddr, ipKey, dstPort)
        var entry = conidByKey[key]?.let { flowsByConId[it] }
        if (entry == null) {
            entry = allocateFlow(key, atyp, udpSocket, clientAddr, socksAddrHeader)
        } else {
            entry.lastUsedMs.set(System.currentTimeMillis())
        }

        val isIpv6 = dstAddress is Inet6Address
        val addrBytes = dstAddress.address
        val addrLen = addrBytes.size + 2
        val innerLen = 3 + addrLen + payload.size
        if (innerLen > 32_760) return

        var flags = if (isIpv6) FLAG_IPV6 else 0
        if (entry.needsRebind.compareAndSet(true, false)) {
            flags = flags or FLAG_REBIND
        }

        val frame = ByteArray(2 + innerLen)
        frame[0] = (innerLen and 0xFF).toByte()
        frame[1] = ((innerLen ushr 8) and 0xFF).toByte()
        frame[2] = flags.toByte()
        frame[3] = (entry.conid and 0xFF).toByte()
        frame[4] = ((entry.conid ushr 8) and 0xFF).toByte()
        System.arraycopy(addrBytes, 0, frame, 5, addrBytes.size)
        val portOffset = 5 + addrBytes.size
        frame[portOffset] = ((dstPort ushr 8) and 0xFF).toByte()
        frame[portOffset + 1] = (dstPort and 0xFF).toByte()
        System.arraycopy(payload, 0, frame, portOffset + 2, payload.size)

        onBytesTx(payload.size.toLong())

        if (!sendQueue.offer(frame)) {
            sendQueue.poll()
            sendQueue.offer(frame)
        }
    }

    fun unregisterSocket(udpSocket: DatagramSocket) {
        synchronized(flowsByConId) {
            val toRemove = flowsByConId.values.filter { it.udpSocket == udpSocket }
            for (entry in toRemove) {
                conidByKey.remove(entry.key)
                if (flowsByConId.remove(entry.conid) != null) {
                    freeConIds.offerLast(entry.conid)
                }
            }
        }
    }

    fun close() {
        closed = true
        sendQueue.clear()
        resetConnection()
        synchronized(flowsByConId) {
            flowsByConId.clear()
            conidByKey.clear()
            freeConIds.clear()
        }
        try {
            workerExecutor.shutdownNow()
        } catch (_: Exception) {
        }
    }

    private fun pruneIdleFlows() {
        val now = System.currentTimeMillis()
        synchronized(flowsByConId) {
            if (flowsByConId.isEmpty()) return
            val expired = flowsByConId.values.filter {
                it.udpSocket.isClosed || (now - it.lastUsedMs.get()) > FLOW_IDLE_MS
            }
            for (old in expired) {
                conidByKey.remove(old.key)
                if (flowsByConId.remove(old.conid) != null) {
                    freeConIds.offerLast(old.conid)
                }
            }
        }
    }

    private fun startSenderLoopOnce() {
        if (!senderStarted.compareAndSet(false, true)) return
        try {
            workerExecutor.execute {
                try {
                    Thread.currentThread().priority = Thread.MAX_PRIORITY
                } catch (_: Throwable) {
                }
                var lastKeepAliveMs = System.currentTimeMillis()
                var lastPruneMs = System.currentTimeMillis()
                val keepAliveFrame = byteArrayOf(0x03, 0x00, FLAG_KEEPALIVE.toByte(), 0x00, 0x00)

                while (!closed) {
                    try {
                        val frame = sendQueue.poll(2, TimeUnit.SECONDS)
                        if (closed) break

                        val now = System.currentTimeMillis()
                        if (now - lastPruneMs >= 5_000L) {
                            pruneIdleFlows()
                            lastPruneMs = now
                        }

                        if (frame != null) {
                            if (!ensureConnected(silentIfFail = false)) continue
                            val out = outputStream
                            if (out != null) {
                                out.write(frame)
                                var batched = 0
                                while (batched < 24) {
                                    val next = sendQueue.poll() ?: break
                                    out.write(next)
                                    batched++
                                }
                                out.flush()
                                lastKeepAliveMs = System.currentTimeMillis()
                            }
                        } else {
                            val ch = channel
                            if (ch != null && ch.isConnected && !ch.isClosed && now - lastKeepAliveMs >= 10_000L) {
                                outputStream?.let { out ->
                                    out.write(keepAliveFrame)
                                    out.flush()
                                    lastKeepAliveMs = now
                                }
                            }
                        }
                    } catch (_: InterruptedException) {
                        break
                    } catch (_: IOException) {
                        resetConnection()
                    } catch (_: Throwable) {
                        resetConnection()
                    }
                }
            }
        } catch (_: Throwable) {
            senderStarted.set(false)
        }
    }

    private fun allocateFlow(
        key: FlowKey,
        atyp: Int,
        udpSocket: DatagramSocket,
        clientAddr: SocketAddress,
        socksAddrHeader: ByteArray
    ): FlowEntry {
        synchronized(flowsByConId) {
            conidByKey[key]?.let { existingId ->
                flowsByConId[existingId]?.let {
                    it.lastUsedMs.set(System.currentTimeMillis())
                    return it
                }
            }

            val now = System.currentTimeMillis()
            val expired = flowsByConId.values.filter {
                it.udpSocket.isClosed || (now - it.lastUsedMs.get()) > FLOW_IDLE_MS
            }
            for (old in expired) {
                conidByKey.remove(old.key)
                if (flowsByConId.remove(old.conid) != null) {
                    freeConIds.offerLast(old.conid)
                }
            }

            val recycled = freeConIds.pollFirst()
            if (recycled != null) {
                val entry = FlowEntry(
                    key, recycled, atyp, udpSocket, clientAddr, socksAddrHeader, AtomicBoolean(true)
                )
                flowsByConId[recycled] = entry
                conidByKey[key] = recycled
                return entry
            }

            repeat(MAX_FLOW_SLOTS) {
                val id = (Math.floorMod(nextConId.getAndIncrement(), MAX_FLOW_SLOTS)) + 1
                if (!flowsByConId.containsKey(id)) {
                    val entry = FlowEntry(
                        key, id, atyp, udpSocket, clientAddr, socksAddrHeader, AtomicBoolean(false)
                    )
                    flowsByConId[id] = entry
                    conidByKey[key] = id
                    return entry
                }
            }

            val oldest = flowsByConId.values.minByOrNull { it.lastUsedMs.get() }
            val chosen = oldest?.conid ?: ((Math.floorMod(nextConId.getAndIncrement(), MAX_FLOW_SLOTS)) + 1)
            oldest?.let { conidByKey.remove(it.key) }
            val entry = FlowEntry(
                key, chosen, atyp, udpSocket, clientAddr, socksAddrHeader, AtomicBoolean(true)
            )
            flowsByConId[chosen] = entry
            conidByKey[key] = chosen
            return entry
        }
    }

    private fun ensureConnected(silentIfFail: Boolean): Boolean {
        val current = channel
        if (current != null && current.isConnected && !current.isClosed && outputStream != null) {
            return true
        }

        val backoffMs = when (connectFailureStreak.get()) {
            0 -> 0L
            1 -> 2_000L
            2 -> 5_000L
            else -> 10_000L
        }
        val now = System.currentTimeMillis()
        if (backoffMs > 0L && (now - lastFailureMs.get()) < backoffMs) {
            return false
        }

        synchronized(lock) {
            val again = channel
            if (again != null && again.isConnected && !again.isClosed && outputStream != null) {
                return true
            }
            if (closed) return false

            val session = sessionProvider()
            if (session == null || !session.isConnected) return false

            var ch: ChannelDirectTCPIP? = null
            try {
                ch = session.openChannel("direct-tcpip") as ChannelDirectTCPIP
                ch.setHost("127.0.0.1")
                ch.setPort(udpgwPort)
                ch.setOrgIPAddress("127.0.0.1")
                ch.setOrgPort(udpgwPort)

                val chIn = DataInputStream(ch.inputStream)
                val chOut = ch.outputStream
                ch.connect(3_500)

                channel = ch
                outputStream = chOut
                lastFailureMs.set(0L)
                connectFailureStreak.set(0)

                if (loggedConnected.compareAndSet(false, true)) {
                    onLog("Motor Juegos / UDP listo (BadVPN UDPGW puerto $udpgwPort)", LogLevel.SUCCESS)
                }

                startReaderThread(ch, chIn)
                return true
            } catch (t: Throwable) {
                val prev = lastFailureMs.getAndSet(System.currentTimeMillis())
                connectFailureStreak.incrementAndGet()
                if (!silentIfFail && prev == 0L) {
                    onLog(
                        "UDPGW puerto $udpgwPort no disponible (${t.message ?: "cerrado"})",
                        LogLevel.WARN
                    )
                }
                try {
                    ch?.disconnect()
                } catch (_: Throwable) {
                }
                channel = null
                outputStream = null
                return false
            }
        }
    }

    private fun startReaderThread(activeChannel: ChannelDirectTCPIP, input: DataInputStream) {
        try {
            workerExecutor.execute {
                try {
                    Thread.currentThread().priority = Thread.MAX_PRIORITY
                } catch (_: Throwable) {
                }
                try {
                    while (!closed && activeChannel.isConnected && !activeChannel.isClosed) {
                        val b0 = input.read()
                        if (b0 == -1) break
                        val b1 = input.read()
                        if (b1 == -1) break
                        val frameLen = (b0 and 0xFF) or ((b1 and 0xFF) shl 8)
                        if (frameLen <= 0 || frameLen > 32_768) break

                        val frame = ByteArray(frameLen)
                        input.readFully(frame)
                        if (frameLen < 3) continue

                        val flags = frame[0].toInt() and 0xFF
                        if ((flags and FLAG_KEEPALIVE) != 0) continue

                        val conid = (frame[1].toInt() and 0xFF) or ((frame[2].toInt() and 0xFF) shl 8)
                        val isReplyIpv6 = (flags and FLAG_IPV6) != 0
                        val addrSize = if (isReplyIpv6) 18 else 6
                        val payloadOffset = 3 + addrSize
                        if (frameLen <= payloadOffset) continue

                        val entry = flowsByConId[conid] ?: continue
                        if (entry.udpSocket.isClosed) {
                            unregisterSocket(entry.udpSocket)
                            continue
                        }
                        entry.lastUsedMs.set(System.currentTimeMillis())

                        val udpPayloadSize = frameLen - payloadOffset
                        onBytesRx(udpPayloadSize.toLong())

                        val headerBytes = if (entry.atyp == 0x01 && !isReplyIpv6) {
                            byteArrayOf(
                                0x01,
                                frame[3], frame[4], frame[5], frame[6],
                                frame[7], frame[8]
                            )
                        } else {
                            entry.socksAddrHeader
                        }

                        val outPacket = ByteArray(3 + headerBytes.size + udpPayloadSize)
                        outPacket[0] = 0
                        outPacket[1] = 0
                        outPacket[2] = 0
                        System.arraycopy(headerBytes, 0, outPacket, 3, headerBytes.size)
                        System.arraycopy(frame, payloadOffset, outPacket, 3 + headerBytes.size, udpPayloadSize)

                        if (loggedFirstReply.compareAndSet(false, true)) {
                            onLog("Paquetes UDP de juegos/cámaras recibiéndose correctamente", LogLevel.SUCCESS)
                        }

                        try {
                            entry.udpSocket.send(
                                DatagramPacket(outPacket, outPacket.size, entry.clientAddr)
                            )
                        } catch (_: IOException) {
                            unregisterSocket(entry.udpSocket)
                        }
                    }
                } catch (_: EOFException) {
                } catch (_: IOException) {
                } catch (_: Throwable) {
                } finally {
                    if (channel == activeChannel) {
                        resetConnection()
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun resetConnection() {
        synchronized(lock) {
            outputStream = null
            try {
                channel?.disconnect()
            } catch (_: Throwable) {
            }
            channel = null
        }
    }

    companion object {
        private const val FLAG_KEEPALIVE = 1 shl 0
        private const val FLAG_REBIND = 1 shl 1
        private const val FLAG_IPV6 = 1 shl 3
        private const val MAX_FLOW_SLOTS = 48
        private const val FLOW_IDLE_MS = 20_000L
    }
}
