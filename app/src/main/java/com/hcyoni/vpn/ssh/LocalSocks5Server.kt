package com.hcyoni.vpn.ssh

import com.hcyoni.vpn.model.LogLevel
import com.jcraft.jsch.ChannelDirectTCPIP
import com.jcraft.jsch.Session
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

class LocalSocks5Server(
    private val sessionProvider: () -> Session?,
    private val dnsPrimary: String,
    private val dnsSecondary: String,
    private val useCustomDns: Boolean = false,
    private val enableIpv6: Boolean,
    private val udpgwEnabled: Boolean,
    private val udpgwPort: Int,
    private val hideServerDetails: Boolean,
    private val onLog: (String, LogLevel) -> Unit
) {
    private data class CachedDnsReply(
        val responseBytes: ByteArray,
        val expiresAtMs: Long
    )

    private data class CachedDomainIp(
        val address: InetAddress,
        val expiresAtMs: Long
    )

    private class DohKeepAliveConn(
        val channel: ChannelDirectTCPIP,
        val tlsSocket: SSLSocket,
        val input: BufferedInputStream,
        val output: OutputStream,
        val hostHeader: String,
        @Volatile var lastUsedMs: Long = System.currentTimeMillis()
    ) {
        fun isUsable(nowMs: Long): Boolean {
            return !tlsSocket.isClosed &&
                channel.isConnected &&
                !channel.isClosed &&
                (nowMs - lastUsedMs) < 10_000L
        }

        fun closeQuietly() {
            try {
                tlsSocket.close()
            } catch (_: Throwable) {
            }
            try {
                channel.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    private val threadCounter = AtomicInteger(0)
    private val dohThreadCounter = AtomicInteger(0)
    private val activeTcpCount = AtomicInteger(0)
    private val activeUdpCount = AtomicInteger(0)

    private val executor = ThreadPoolExecutor(
        16,
        380,
        45L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        ThreadFactory { runnable ->
            Thread(runnable, "HCYoni-Socks-${threadCounter.incrementAndGet()}").apply {
                isDaemon = true
            }
        }
    )
    private val dohTimeoutExecutor = ThreadPoolExecutor(
        6,
        16,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(128),
        ThreadFactory { runnable ->
            Thread(runnable, "HCYoni-DoH-${dohThreadCounter.incrementAndGet()}").apply {
                isDaemon = true
            }
        }
    )
    private val dispatcher = executor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    private val activeSockets = ConcurrentHashMap.newKeySet<Closeable>()
    private val activeChannels = ConcurrentHashMap.newKeySet<ChannelDirectTCPIP>()
    private val domainIpv4Cache = ConcurrentHashMap<String, CachedDomainIp>()
    private val dnsWireCache = ConcurrentHashMap<String, CachedDnsReply>()
    private val inFlightDns = ConcurrentHashMap<String, CompletableFuture<ByteArray?>>()
    private val dohPool = ConcurrentLinkedDeque<DohKeepAliveConn>()

    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    private val loggedFirstSuccess = AtomicBoolean(false)
    private val lastErrorLogMs = AtomicLong(0L)
    private val lastCustomDnsWarnMs = AtomicLong(0L)
    private val tcp53BlockedUntilMs = AtomicLong(0L)

    val txBytes = AtomicLong(0L)
    val rxBytes = AtomicLong(0L)

    private val udpgwClient: BadVpnUdpgwClient? = if (udpgwEnabled) {
        BadVpnUdpgwClient(
            sessionProvider = sessionProvider,
            udpgwPort = udpgwPort,
            onBytesTx = { txBytes.addAndGet(it) },
            onBytesRx = { rxBytes.addAndGet(it) },
            onLog = onLog
        )
    } else {
        null
    }

    @Volatile
    var listeningPort: Int = 0
        private set

    fun start(): Int {
        val server = ServerSocket(0, 256, InetAddress.getByName("127.0.0.1"))
        serverSocket = server
        listeningPort = server.localPort

        udpgwClient?.prewarmAsync()

        acceptJob = scope.launch {
            while (isActive && !server.isClosed) {
                try {
                    val client = server.accept()
                    try {
                        client.tcpNoDelay = true
                        client.receiveBufferSize = 131_072
                        client.sendBufferSize = 131_072
                    } catch (_: Throwable) {
                    }
                    activeSockets.add(client)
                    try {
                        launch { handleClient(client) }
                    } catch (_: Throwable) {
                        activeSockets.remove(client)
                        try {
                            client.close()
                        } catch (_: Throwable) {
                        }
                    }
                } catch (_: IOException) {
                    break
                } catch (_: Throwable) {
                    break
                }
            }
        }

        // Pre-calentar 1 túnel DNS DoH al iniciar
        scope.launch {
            openDohWithHardTimeout("1.1.1.1", "cloudflare-dns.com")?.let { conn ->
                if (dohPool.size < 2) dohPool.offerFirst(conn) else conn.closeQuietly()
            }
        }
        return listeningPort
    }

    // Sonda real de conectividad extremo a extremo por dentro del túnel SSH
    fun probeTunnelConnectivity(): Boolean {
        val session = sessionProvider() ?: return false
        if (!session.isConnected) return false
        val query = buildDnsAQuery("one.one.one.one") ?: return false
        val resp = resolveDnsOverHttps443(query) ?: return false
        return parseFirstARecord(resp) != null
    }

    fun stop() {
        try {
            udpgwClient?.close()
        } catch (_: Exception) {
        }
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        listeningPort = 0

        while (true) {
            val conn = dohPool.pollFirst() ?: break
            conn.closeQuietly()
        }

        inFlightDns.values.forEach { it.complete(null) }
        inFlightDns.clear()

        activeChannels.forEach { ch ->
            try {
                ch.disconnect()
            } catch (_: Exception) {
            }
        }
        activeChannels.clear()

        activeSockets.forEach { sock ->
            try {
                sock.close()
            } catch (_: Exception) {
            }
        }
        activeSockets.clear()
        domainIpv4Cache.clear()
        dnsWireCache.clear()

        acceptJob?.cancel()
        scope.cancel()
        try {
            dohTimeoutExecutor.shutdownNow()
        } catch (_: Exception) {
        }
        try {
            executor.shutdownNow()
        } catch (_: Exception) {
        }
    }

    private suspend fun handleClient(client: Socket) {
        try {
            val input = DataInputStream(client.getInputStream())
            val output = client.getOutputStream()

            val ver = input.readUnsignedByte()
            if (ver != 0x05) return
            val nMethods = input.readUnsignedByte()
            val methods = ByteArray(nMethods)
            input.readFully(methods)

            if (!methods.contains(0x00.toByte())) {
                output.write(byteArrayOf(0x05, 0xFF.toByte()))
                output.flush()
                return
            }
            output.write(byteArrayOf(0x05, 0x00))
            output.flush()

            val reqVer = input.readUnsignedByte()
            val cmd = input.readUnsignedByte()
            input.readUnsignedByte()
            val atyp = input.readUnsignedByte()
            if (reqVer != 0x05) return

            val destHost = when (atyp) {
                0x01 -> {
                    val addr = ByteArray(4)
                    input.readFully(addr)
                    InetAddress.getByAddress(addr).hostAddress ?: "0.0.0.0"
                }
                0x03 -> {
                    val len = input.readUnsignedByte()
                    val domain = ByteArray(len)
                    input.readFully(domain)
                    String(domain, Charsets.UTF_8)
                }
                0x04 -> {
                    val addr = ByteArray(16)
                    input.readFully(addr)
                    InetAddress.getByAddress(addr).hostAddress ?: "::"
                }
                else -> {
                    sendSocksReply(output, 0x08)
                    return
                }
            }
            val destPort = input.readUnsignedShort()

            when (cmd) {
                0x01 -> handleTcpConnect(client, input, output, atyp, destHost, destPort)
                0x03 -> handleUdpAssociate(client, input, output)
                else -> sendSocksReply(output, 0x07)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
        } finally {
            activeSockets.remove(client)
            try {
                client.close()
            } catch (_: Throwable) {
            }
        }
    }

    private suspend fun handleTcpConnect(
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        atyp: Int,
        destHost: String,
        destPort: Int
    ) {
        if (atyp == 0x04 && !enableIpv6) {
            sendSocksReply(clientOut, 0x04)
            return
        }

        if (destPort == 853 || isBlockedSpecialHost(destHost)) {
            sendSocksReply(clientOut, 0x05)
            return
        }

        val session = sessionProvider()
        if (session == null || !session.isConnected) {
            sendSocksReply(clientOut, 0x01)
            return
        }

        if (activeTcpCount.incrementAndGet() > MAX_ACTIVE_TCP) {
            activeTcpCount.decrementAndGet()
            try {
                sendSocksReply(clientOut, 0x01)
            } catch (_: Throwable) {
            }
            return
        }

        var channel: ChannelDirectTCPIP? = null
        try {
            channel = session.openChannel("direct-tcpip") as ChannelDirectTCPIP
            channel.setHost(destHost)
            channel.setPort(destPort)
            channel.setOrgIPAddress("127.0.0.1")
            channel.setOrgPort(client.port)

            val sshIn = channel.inputStream
            val sshOut = channel.outputStream
            channel.connect(8_000)
            activeChannels.add(channel)

            sendSocksReply(clientOut, 0x00)

            if (loggedFirstSuccess.compareAndSet(false, true)) {
                val targetLabel = if (hideServerDetails) "destino remoto" else "$destHost:$destPort"
                onLog("Primer enlace TCP activo hacia $targetLabel", LogLevel.SUCCESS)
            }

            val lastActivityMs = AtomicLong(System.currentTimeMillis())
            val downDone = AtomicBoolean(false)

            coroutineScope {
                val up = launch {
                    copyStreamFast(clientIn, sshOut, 24_576) { bytes ->
                        lastActivityMs.set(System.currentTimeMillis())
                        txBytes.addAndGet(bytes)
                    }
                    try {
                        sshOut.close()
                    } catch (_: Exception) {
                    }
                }
                val down = launch {
                    copyStreamFast(sshIn, clientOut, 65_536) { bytes ->
                        lastActivityMs.set(System.currentTimeMillis())
                        rxBytes.addAndGet(bytes)
                    }
                    downDone.set(true)
                    try {
                        client.shutdownOutput()
                    } catch (_: Exception) {
                    }
                    try {
                        client.close()
                    } catch (_: Exception) {
                    }
                }
                // Sin polling periódico mientras ambos sentidos están vivos; solo vigila tras cierre de subida
                val halfCloseReaper = launch {
                    up.join()
                    while (isActive && !downDone.get()) {
                        delay(3_000)
                        if (System.currentTimeMillis() - lastActivityMs.get() >= 15_000L) {
                            try {
                                channel.disconnect()
                            } catch (_: Exception) {
                            }
                            break
                        }
                    }
                }
                down.join()
                up.join()
                halfCloseReaper.cancel()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (!loggedFirstSuccess.get() && destPort != 80) {
                logRateLimited("Enlace TCP no abierto ($destPort): ${t.message ?: "cerrado"}")
            }
            try {
                sendSocksReply(clientOut, 0x05)
            } catch (_: Throwable) {
            }
        } finally {
            activeTcpCount.decrementAndGet()
            if (channel != null) {
                activeChannels.remove(channel)
                try {
                    channel.disconnect()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private suspend fun handleUdpAssociate(
        controlSocket: Socket,
        controlIn: InputStream,
        controlOut: OutputStream
    ) {
        val currentUdp = activeUdpCount.incrementAndGet()
        if (currentUdp > MAX_ACTIVE_UDP_HARD) {
            activeUdpCount.decrementAndGet()
            try {
                sendSocksReply(controlOut, 0x01)
            } catch (_: Throwable) {
            }
            return
        }

        val udpSocket = try {
            DatagramSocket(0, InetAddress.getByName("127.0.0.1")).apply {
                receiveBufferSize = 65_536
                sendBufferSize = 65_536
                trafficClass = 0x10
            }
        } catch (t: Throwable) {
            activeUdpCount.decrementAndGet()
            logRateLimited("Error creando socket UDP: ${t.message ?: "límite del sistema"}")
            try {
                sendSocksReply(controlOut, 0x01)
            } catch (_: Throwable) {
            }
            return
        }

        activeSockets.add(udpSocket)
        val udpPort = udpSocket.localPort
        // 0 = nuevo, 1 = DNS (prioridad garantizada), 2 = bloqueado QUIC/LAN, 3 = juego/llamada/cámara
        val sessionKind = AtomicInteger(0)

        try {
            controlOut.write(
                byteArrayOf(
                    0x05, 0x00, 0x00, 0x01,
                    127, 0, 0, 1,
                    ((udpPort ushr 8) and 0xFF).toByte(),
                    (udpPort and 0xFF).toByte()
                )
            )
            controlOut.flush()

            coroutineScope {
                val udpJob = launch {
                    try {
                        Thread.currentThread().priority = Thread.MAX_PRIORITY
                    } catch (_: Throwable) {
                    }
                    val buf = ByteArray(8192)
                    while (isActive && !udpSocket.isClosed) {
                        try {
                            val packet = DatagramPacket(buf, buf.size)
                            udpSocket.receive(packet)
                            val data = packet.data.copyOf(packet.length)
                            val senderAddr = packet.socketAddress
                            processUdpPacketDispatch(
                                parentScope = this,
                                udpSocket = udpSocket,
                                clientAddr = senderAddr,
                                data = data,
                                onMarkDnsSession = {
                                    if (sessionKind.compareAndSet(0, 1)) {
                                        try {
                                            controlSocket.soTimeout = 2_000
                                        } catch (_: Exception) {
                                        }
                                    }
                                },
                                onMarkBlockedSession = {
                                    if (sessionKind.compareAndSet(0, 2)) {
                                        try {
                                            controlSocket.soTimeout = 250
                                        } catch (_: Exception) {
                                        }
                                    }
                                },
                                onMarkActiveUdpSession = {
                                    if (sessionKind.getAndSet(3) != 3) {
                                        try {
                                            controlSocket.soTimeout = 0
                                        } catch (_: Exception) {
                                        }
                                    }
                                }
                            )
                        } catch (_: IOException) {
                            break
                        } catch (_: Throwable) {
                            break
                        }
                    }
                }

                val sink = ByteArray(64)
                while (isActive && !controlSocket.isClosed) {
                    val n = try {
                        controlIn.read(sink)
                    } catch (_: Throwable) {
                        -1
                    }
                    if (n <= 0) break
                }
                udpJob.cancel()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
        } finally {
            activeUdpCount.decrementAndGet()
            udpgwClient?.unregisterSocket(udpSocket)
            activeSockets.remove(udpSocket)
            try {
                udpSocket.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun processUdpPacketDispatch(
        parentScope: CoroutineScope,
        udpSocket: DatagramSocket,
        clientAddr: SocketAddress,
        data: ByteArray,
        onMarkDnsSession: () -> Unit,
        onMarkBlockedSession: () -> Unit,
        onMarkActiveUdpSession: () -> Unit
    ) {
        if (data.size < 10) return
        if (data[2].toInt() != 0) return

        val atyp = data[3].toInt() and 0xFF
        val addrEnd: Int
        var domainToResolve: String? = null
        var directInet: InetAddress? = null
        val nowMs = System.currentTimeMillis()

        when (atyp) {
            0x01 -> {
                addrEnd = 8
                if (data.size <= addrEnd + 2) return
                directInet = InetAddress.getByAddress(data.copyOfRange(4, 8))
            }
            0x03 -> {
                val dLen = data[4].toInt() and 0xFF
                addrEnd = 5 + dLen
                if (data.size <= addrEnd + 2) return
                val hostName = String(data.copyOfRange(5, addrEnd), Charsets.UTF_8)
                val cached = domainIpv4Cache[hostName]
                if (cached != null && nowMs < cached.expiresAtMs) {
                    directInet = cached.address
                } else {
                    domainToResolve = hostName
                }
            }
            0x04 -> {
                addrEnd = 20
                if (data.size <= addrEnd + 2) return
                directInet = InetAddress.getByAddress(data.copyOfRange(4, 20))
            }
            else -> return
        }

        val headerEnd = addrEnd + 2
        if (data.size <= headerEnd) return

        val dstPort = ((data[addrEnd].toInt() and 0xFF) shl 8) or (data[addrEnd + 1].toInt() and 0xFF)
        val payload = data.copyOfRange(headerEnd, data.size)

        // Prioridad absoluta a DNS (puerto 53) aunque haya ráfaga UDP
        if (dstPort == 53) {
            onMarkDnsSession()
            parentScope.launch {
                try {
                    txBytes.addAndGet(payload.size.toLong())
                    val dnsResponse = resolveDnsWithCache(payload) ?: return@launch
                    rxBytes.addAndGet(dnsResponse.size.toLong())

                    val headerSlice = data.copyOfRange(0, headerEnd)
                    headerSlice[0] = 0
                    headerSlice[1] = 0
                    headerSlice[2] = 0

                    val outPacket = ByteArray(headerSlice.size + dnsResponse.size)
                    System.arraycopy(headerSlice, 0, outPacket, 0, headerSlice.size)
                    System.arraycopy(dnsResponse, 0, outPacket, headerSlice.size, dnsResponse.size)
                    if (!udpSocket.isClosed) {
                        udpSocket.send(DatagramPacket(outPacket, outPacket.size, clientAddr))
                    }
                } catch (_: Throwable) {
                }
            }
            return
        }

        if (activeUdpCount.get() > MAX_ACTIVE_NON_DNS_UDP) {
            onMarkBlockedSession()
            return
        }

        if (dstPort in NON_GAME_UDP_BLOCK_PORTS) {
            onMarkBlockedSession()
            return
        }
        if (!udpgwEnabled || udpgwClient == null) {
            onMarkBlockedSession()
            return
        }
        if (atyp == 0x04 && !enableIpv6) {
            onMarkBlockedSession()
            return
        }

        val knownInet = directInet
        if (knownInet != null && isBlockedSpecialAddress(knownInet)) {
            onMarkBlockedSession()
            return
        }

        onMarkActiveUdpSession()
        val socksAddrHeader = data.copyOfRange(3, headerEnd)
        if (knownInet != null) {
            udpgwClient.sendUdpPacket(
                udpSocket = udpSocket,
                clientAddr = clientAddr,
                atyp = atyp,
                dstAddress = knownInet,
                dstPort = dstPort,
                socksAddrHeader = socksAddrHeader,
                payload = payload
            )
        } else if (domainToResolve != null) {
            val host = domainToResolve
            if (isBlockedSpecialHost(host)) return
            parentScope.launch {
                try {
                    val resolved = resolveDomainViaTunnel(host) ?: return@launch
                    if (isBlockedSpecialAddress(resolved)) return@launch
                    udpgwClient.sendUdpPacket(
                        udpSocket = udpSocket,
                        clientAddr = clientAddr,
                        atyp = atyp,
                        dstAddress = resolved,
                        dstPort = dstPort,
                        socksAddrHeader = socksAddrHeader,
                        payload = payload
                    )
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun isBlockedSpecialHost(host: String): Boolean {
        val h = host.trim().lowercase()
        if (h.isEmpty()) return true
        if (h == "localhost" || h == "198.18.0.2") return true
        if (h.contains(':')) {
            val clean = h.removePrefix("[").substringBefore(']').substringBefore('%')
            return clean == "::" || clean == "::1" || clean.startsWith("ff")
        }
        val parts = h.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        val c = parts[2].toIntOrNull() ?: return false
        val d = parts[3].toIntOrNull() ?: return false
        if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) return false
        return a == 0 || a == 127 || a >= 224
    }

    private fun isBlockedSpecialAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isMulticastAddress) {
            return true
        }
        val raw = addr.address
        if (raw.size == 4) {
            val first = raw[0].toInt() and 0xFF
            if (first == 0 || first == 127 || first >= 224) return true
        }
        return false
    }

    private fun buildInstantEmptyAaaaReply(query: ByteArray): ByteArray? {
        if (enableIpv6 || query.size < 17) return null
        val qdCount = ((query[4].toInt() and 0xFF) shl 8) or (query[5].toInt() and 0xFF)
        if (qdCount != 1) return null
        val qEnd = skipDnsName(query, 12)
        if (qEnd <= 12 || qEnd + 4 > query.size) return null
        val qType = ((query[qEnd].toInt() and 0xFF) shl 8) or (query[qEnd + 1].toInt() and 0xFF)
        val qClass = ((query[qEnd + 2].toInt() and 0xFF) shl 8) or (query[qEnd + 3].toInt() and 0xFF)
        if (qType != 28 || qClass != 1) return null

        val out = query.copyOfRange(0, qEnd + 4)
        out[2] = ((query[2].toInt() and 0x79) or 0x80).toByte()
        out[3] = 0x80.toByte()
        out[4] = 0x00
        out[5] = 0x01
        out[6] = 0x00
        out[7] = 0x00
        out[8] = 0x00
        out[9] = 0x00
        out[10] = 0x00
        out[11] = 0x00
        return out
    }

    private fun resolveDnsWithCache(query: ByteArray): ByteArray? {
        if (query.size < 12) return null

        buildInstantEmptyAaaaReply(query)?.let { return it }

        val keyBytes = query.copyOfRange(2, query.size)
        val cacheKey = Base64.getEncoder().encodeToString(keyBytes)
        val now = System.currentTimeMillis()

        val cached = dnsWireCache[cacheKey]
        if (cached != null && now < cached.expiresAtMs && cached.responseBytes.size >= 2) {
            val clone = cached.responseBytes.clone()
            clone[0] = query[0]
            clone[1] = query[1]
            return clone
        }

        val leaderFuture = CompletableFuture<ByteArray?>()
        val existing = inFlightDns.putIfAbsent(cacheKey, leaderFuture)
        if (existing != null) {
            val shared = try {
                existing.get(4_500L, TimeUnit.MILLISECONDS)
            } catch (_: Throwable) {
                null
            }
            if (shared != null && shared.size >= 2) {
                val clone = shared.clone()
                clone[0] = query[0]
                clone[1] = query[1]
                return clone
            }
            return null
        }

        return try {
            val resp = resolveDnsUncached(query)
            if (resp != null) {
                cacheDnsReply(cacheKey, resp)
            }
            leaderFuture.complete(resp?.clone())
            resp
        } catch (_: Throwable) {
            leaderFuture.complete(null)
            null
        } finally {
            inFlightDns.remove(cacheKey, leaderFuture)
        }
    }

    private fun parseDnsTtlMs(resp: ByteArray): Long {
        if (resp.size < 12) return 30_000L
        val rcode = resp[3].toInt() and 0x0F
        val qdCount = ((resp[4].toInt() and 0xFF) shl 8) or (resp[5].toInt() and 0xFF)
        val anCount = ((resp[6].toInt() and 0xFF) shl 8) or (resp[7].toInt() and 0xFF)
        if (rcode != 0 || anCount <= 0) return 15_000L

        var pos = 12
        repeat(qdCount) {
            pos = skipDnsName(resp, pos)
            if (pos < 0 || pos + 4 > resp.size) return 45_000L
            pos += 4
        }

        var minTtlSec = Long.MAX_VALUE
        repeat(anCount) {
            pos = skipDnsName(resp, pos)
            if (pos < 0 || pos + 10 > resp.size) return@repeat
            val ttl = ((resp[pos + 4].toLong() and 0xFF) shl 24) or
                ((resp[pos + 5].toLong() and 0xFF) shl 16) or
                ((resp[pos + 6].toLong() and 0xFF) shl 8) or
                (resp[pos + 7].toLong() and 0xFF)
            val rdLen = ((resp[pos + 8].toInt() and 0xFF) shl 8) or (resp[pos + 9].toInt() and 0xFF)
            if (ttl in 1L..86_400L && ttl < minTtlSec) {
                minTtlSec = ttl
            }
            pos += 10 + rdLen
        }
        val effectiveSec = if (minTtlSec == Long.MAX_VALUE) 45L else minTtlSec.coerceIn(30L, 300L)
        return effectiveSec * 1_000L
    }

    private fun cacheDnsReply(cacheKey: String, resp: ByteArray) {
        val now = System.currentTimeMillis()
        if (dnsWireCache.size > 4000) {
            val expiredKeys = dnsWireCache.entries.filter { now >= it.value.expiresAtMs }.map { it.key }
            if (expiredKeys.isNotEmpty()) {
                expiredKeys.forEach { dnsWireCache.remove(it) }
            } else {
                dnsWireCache.clear()
            }
        }
        val ttlMs = parseDnsTtlMs(resp)
        dnsWireCache[cacheKey] = CachedDnsReply(resp.clone(), now + ttlMs)
    }

    private fun resolveDnsUncached(query: ByteArray): ByteArray? {
        if (useCustomDns) {
            val now = System.currentTimeMillis()
            if (now >= tcp53BlockedUntilMs.get()) {
                val tcpResp = resolveDnsOverSshTcp(query, listOf(dnsPrimary, dnsSecondary))
                if (tcpResp != null) return tcpResp
                tcp53BlockedUntilMs.set(now + 180_000L)
                val prevWarn = lastCustomDnsWarnMs.get()
                if (now - prevWarn >= 60_000L && lastCustomDnsWarnMs.compareAndSet(prevWarn, now)) {
                    onLog("DNS personalizado no respondió por TCP 53; usando respaldo DoH", LogLevel.WARN)
                }
            }
        }
        return resolveDnsOverHttps443(query)
    }

    private fun resolveDomainViaTunnel(domain: String): InetAddress? {
        val now = System.currentTimeMillis()
        domainIpv4Cache[domain]?.let { cached ->
            if (now < cached.expiresAtMs) return cached.address
        }

        if (Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(domain)) {
            return try {
                InetAddress.getByName(domain).also {
                    putDomainIpv4Cache(domain, it, now + 300_000L)
                }
            } catch (_: Exception) {
                null
            }
        }

        val query = buildDnsAQuery(domain) ?: return null
        val resp = resolveDnsWithCache(query) ?: return null
        val parsed = parseFirstARecord(resp) ?: return null
        putDomainIpv4Cache(domain, parsed, now + parseDnsTtlMs(resp))
        return parsed
    }

    private fun putDomainIpv4Cache(domain: String, addr: InetAddress, expiresAtMs: Long) {
        val now = System.currentTimeMillis()
        if (domainIpv4Cache.size > 1000) {
            val expired = domainIpv4Cache.entries.filter { now >= it.value.expiresAtMs }.map { it.key }
            if (expired.isNotEmpty()) {
                expired.forEach { domainIpv4Cache.remove(it) }
            } else {
                domainIpv4Cache.clear()
            }
        }
        domainIpv4Cache[domain] = CachedDomainIp(addr, expiresAtMs)
    }

    private fun buildDnsAQuery(domain: String): ByteArray? {
        val labels = domain.trim().trimEnd('.').split(".")
        if (labels.isEmpty()) return null
        val out = ByteArrayOutputStream(64)
        out.write(byteArrayOf(0x48, 0x43, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
        for (lbl in labels) {
            val bytes = lbl.toByteArray(Charsets.UTF_8)
            if (bytes.isEmpty() || bytes.size > 63) return null
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0x00)
        out.write(byteArrayOf(0x00, 0x01, 0x00, 0x01))
        return out.toByteArray()
    }

    private fun parseFirstARecord(resp: ByteArray): InetAddress? {
        if (resp.size < 12) return null
        val qdCount = ((resp[4].toInt() and 0xFF) shl 8) or (resp[5].toInt() and 0xFF)
        val anCount = ((resp[6].toInt() and 0xFF) shl 8) or (resp[7].toInt() and 0xFF)
        if (anCount <= 0) return null

        var pos = 12
        repeat(qdCount) {
            pos = skipDnsName(resp, pos)
            if (pos < 0 || pos + 4 > resp.size) return null
            pos += 4
        }

        repeat(anCount) {
            pos = skipDnsName(resp, pos)
            if (pos < 0 || pos + 10 > resp.size) return null
            val rType = ((resp[pos].toInt() and 0xFF) shl 8) or (resp[pos + 1].toInt() and 0xFF)
            val rdLen = ((resp[pos + 8].toInt() and 0xFF) shl 8) or (resp[pos + 9].toInt() and 0xFF)
            pos += 10
            if (pos + rdLen > resp.size) return null
            if (rType == 1 && rdLen == 4) {
                return InetAddress.getByAddress(resp.copyOfRange(pos, pos + 4))
            }
            pos += rdLen
        }
        return null
    }

    private fun skipDnsName(buf: ByteArray, start: Int): Int {
        var pos = start
        var steps = 0
        while (pos < buf.size && steps++ < 128) {
            val len = buf[pos].toInt() and 0xFF
            if (len == 0) return pos + 1
            if ((len and 0xC0) == 0xC0) return if (pos + 2 <= buf.size) pos + 2 else -1
            pos += 1 + len
        }
        return -1
    }

    private fun resolveDnsOverSshTcp(query: ByteArray, dnsTargets: List<String>): ByteArray? {
        val session = sessionProvider() ?: return null
        if (!session.isConnected) return null

        val targets = dnsTargets
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        for (dnsHost in targets) {
            var ch: ChannelDirectTCPIP? = null
            try {
                ch = session.openChannel("direct-tcpip") as ChannelDirectTCPIP
                ch.setHost(dnsHost)
                ch.setPort(53)
                ch.setOrgIPAddress("127.0.0.1")
                ch.setOrgPort(53)

                val chIn = DataInputStream(ch.inputStream)
                val chOut = ch.outputStream
                ch.connect(1_100)
                activeChannels.add(ch)

                val framed = ByteArray(2 + query.size)
                framed[0] = ((query.size ushr 8) and 0xFF).toByte()
                framed[1] = (query.size and 0xFF).toByte()
                System.arraycopy(query, 0, framed, 2, query.size)
                chOut.write(framed)
                chOut.flush()

                val respLen = chIn.readUnsignedShort()
                if (respLen <= 0 || respLen > 8192) continue
                val resp = ByteArray(respLen)
                chIn.readFully(resp)
                return resp
            } catch (_: Exception) {
            } finally {
                if (ch != null) {
                    activeChannels.remove(ch)
                    try {
                        ch.disconnect()
                    } catch (_: Exception) {
                    }
                }
            }
        }
        return null
    }

    private fun resolveDnsOverHttps443(query: ByteArray): ByteArray? {
        val now = System.currentTimeMillis()
        while (true) {
            val pooled = dohPool.pollFirst() ?: break
            if (!pooled.isUsable(now)) {
                pooled.closeQuietly()
                continue
            }
            val result = executeDohWithHardTimeout(pooled, query)
            if (result != null) {
                return result
            }
            pooled.closeQuietly()
        }

        val endpoints = listOf("1.1.1.1" to "cloudflare-dns.com", "8.8.8.8" to "dns.google")
        for ((ip, hostHeader) in endpoints) {
            val fresh = openDohWithHardTimeout(ip, hostHeader) ?: continue
            val result = executeDohWithHardTimeout(fresh, query)
            if (result != null) {
                return result
            }
            fresh.closeQuietly()
        }
        return null
    }

    private fun openDohWithHardTimeout(ip: String, hostHeader: String): DohKeepAliveConn? {
        val pendingCh = AtomicReference<ChannelDirectTCPIP?>(null)
        val fut = CompletableFuture.supplyAsync({
            openDohConnection(ip, hostHeader, pendingCh)
        }, dohTimeoutExecutor)
        return try {
            fut.get(4_000L, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            fut.cancel(true)
            try {
                pendingCh.get()?.disconnect()
            } catch (_: Throwable) {
            }
            null
        }
    }

    private fun executeDohWithHardTimeout(conn: DohKeepAliveConn, query: ByteArray): ByteArray? {
        val fut = CompletableFuture.supplyAsync({
            executeDohPost(conn, query)
        }, dohTimeoutExecutor)
        return try {
            fut.get(3_500L, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            fut.cancel(true)
            conn.closeQuietly()
            null
        }
    }

    private fun openDohConnection(
        ip: String,
        hostHeader: String,
        pendingChRef: AtomicReference<ChannelDirectTCPIP?>
    ): DohKeepAliveConn? {
        val session = sessionProvider() ?: return null
        if (!session.isConnected) return null

        var ch: ChannelDirectTCPIP? = null
        var tlsSock: SSLSocket? = null
        return try {
            ch = session.openChannel("direct-tcpip") as ChannelDirectTCPIP
            pendingChRef.set(ch)
            ch.setHost(ip)
            ch.setPort(443)
            ch.setOrgIPAddress("127.0.0.1")
            ch.setOrgPort(443)
            val chIn = ch.inputStream
            val chOut = ch.outputStream
            ch.connect(3_500)

            val adapter = ChannelSocketAdapter(ch, ip, 443, chIn, chOut)
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            tlsSock = factory.createSocket(adapter, hostHeader, 443, true) as SSLSocket
            tlsSock.soTimeout = 3_500
            tlsSock.startHandshake()

            DohKeepAliveConn(
                channel = ch,
                tlsSocket = tlsSock,
                input = BufferedInputStream(tlsSock.inputStream, 8192),
                output = tlsSock.outputStream,
                hostHeader = hostHeader
            )
        } catch (_: Throwable) {
            try {
                tlsSock?.close()
            } catch (_: Throwable) {
            }
            try {
                ch?.disconnect()
            } catch (_: Throwable) {
            }
            null
        }
    }

    private fun executeDohPost(conn: DohKeepAliveConn, query: ByteArray): ByteArray? {
        try {
            val reqHeaders = "POST /dns-query HTTP/1.1\r\n" +
                "Host: ${conn.hostHeader}\r\n" +
                "Content-Type: application/dns-message\r\n" +
                "Accept: application/dns-message\r\n" +
                "Content-Length: ${query.size}\r\n" +
                "Connection: keep-alive\r\n\r\n"

            conn.output.write(reqHeaders.toByteArray(Charsets.ISO_8859_1))
            conn.output.write(query)
            conn.output.flush()

            val statusLine = readHttpLine(conn.input) ?: return null
            if (!statusLine.contains(" 200 ")) return null

            var contentLength = -1
            var isChunked = false
            var connectionClose = false

            while (true) {
                val line = readHttpLine(conn.input) ?: return null
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase()
                    val value = line.substring(colon + 1).trim()
                    when (key) {
                        "content-length" -> contentLength = value.toIntOrNull() ?: -1
                        "transfer-encoding" -> if (value.contains("chunked", ignoreCase = true)) isChunked = true
                        "connection" -> if (value.contains("close", ignoreCase = true)) connectionClose = true
                    }
                }
            }

            val body = when {
                isChunked -> readChunkedBody(conn.input)
                contentLength in 1..16_384 -> {
                    val buf = ByteArray(contentLength)
                    DataInputStream(conn.input).readFully(buf)
                    buf
                }
                else -> null
            } ?: return null

            conn.lastUsedMs = System.currentTimeMillis()
            if (!connectionClose && dohPool.size < 4) {
                dohPool.offerFirst(conn)
            } else {
                conn.closeQuietly()
            }
            return body
        } catch (_: Throwable) {
            return null
        }
    }

    private fun readHttpLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) return if (buf.size() == 0) null else buf.toString(Charsets.ISO_8859_1.name())
            if (b == '\n'.code) {
                val raw = buf.toByteArray()
                val len = if (raw.isNotEmpty() && raw[raw.size - 1] == '\r'.code.toByte()) raw.size - 1 else raw.size
                return String(raw, 0, len, Charsets.ISO_8859_1)
            }
            if (buf.size() < 8192) buf.write(b)
        }
    }

    private fun readChunkedBody(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream(512)
        val din = DataInputStream(input)
        while (true) {
            val sizeLine = readHttpLine(input) ?: return null
            val chunkSize = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: return null
            if (chunkSize == 0) {
                while (true) {
                    val trailer = readHttpLine(input) ?: break
                    if (trailer.isEmpty()) break
                }
                return out.toByteArray()
            }
            if (chunkSize < 0 || chunkSize > 16_384) return null
            val chunk = ByteArray(chunkSize)
            din.readFully(chunk)
            out.write(chunk)
            readHttpLine(input)
        }
    }

    private fun copyStreamFast(
        input: InputStream,
        output: OutputStream,
        bufSize: Int,
        onBytes: (Long) -> Unit
    ) {
        val buffer = ByteArray(bufSize)
        try {
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                output.write(buffer, 0, read)
                onBytes(read.toLong())
                if (input.available() <= 0) {
                    output.flush()
                }
            }
        } catch (_: EOFException) {
        } catch (_: IOException) {
        } catch (_: Throwable) {
        }
    }

    private fun sendSocksReply(out: OutputStream, rep: Int) {
        out.write(byteArrayOf(0x05, rep.toByte(), 0x00, 0x01, 0, 0, 0, 0, 0, 0))
        out.flush()
    }

    private fun logRateLimited(msg: String) {
        val now = System.currentTimeMillis()
        val prev = lastErrorLogMs.get()
        if (now - prev >= 15_000 && lastErrorLogMs.compareAndSet(prev, now)) {
            onLog(msg, LogLevel.WARN)
        }
    }

    private class ChannelSocketAdapter(
        private val channel: ChannelDirectTCPIP,
        private val remoteIp: String,
        private val remotePort: Int,
        private val input: InputStream,
        private val output: OutputStream
    ) : Socket() {
        @Volatile
        private var closedFlag = false
        @Volatile
        private var inputShutdownFlag = false
        @Volatile
        private var outputShutdownFlag = false
        private var timeoutMs = 0

        private val cachedRemoteAddr: InetAddress by lazy {
            try {
                val parts = remoteIp.split('.').map { it.toInt().toByte() }.toByteArray()
                InetAddress.getByAddress(remoteIp, parts)
            } catch (_: Throwable) {
                InetAddress.getLoopbackAddress()
            }
        }

        override fun getInputStream(): InputStream = input
        override fun getOutputStream(): OutputStream = output
        override fun isConnected(): Boolean = channel.isConnected && !closedFlag
        override fun isClosed(): Boolean = closedFlag || channel.isClosed
        override fun isBound(): Boolean = true
        override fun getInetAddress(): InetAddress = cachedRemoteAddr
        override fun getPort(): Int = remotePort
        override fun getLocalAddress(): InetAddress = InetAddress.getLoopbackAddress()
        override fun getLocalPort(): Int = 1080
        override fun setSoTimeout(timeout: Int) {
            timeoutMs = timeout
        }

        override fun getSoTimeout(): Int = timeoutMs
        override fun setTcpNoDelay(on: Boolean) {}
        override fun getTcpNoDelay(): Boolean = true
        override fun setKeepAlive(on: Boolean) {}
        override fun getKeepAlive(): Boolean = true
        override fun shutdownInput() {
            inputShutdownFlag = true
        }

        override fun shutdownOutput() {
            outputShutdownFlag = true
            try {
                output.close()
            } catch (_: Throwable) {
            }
        }

        override fun isInputShutdown(): Boolean = inputShutdownFlag
        override fun isOutputShutdown(): Boolean = outputShutdownFlag
        override fun close() {
            closedFlag = true
            try {
                channel.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        private val NON_GAME_UDP_BLOCK_PORTS = setOf(80, 137, 138, 139, 443, 1900, 5353)
        private const val MAX_ACTIVE_TCP = 160
        private const val MAX_ACTIVE_NON_DNS_UDP = 128
        private const val MAX_ACTIVE_UDP_HARD = 160
    }
}
