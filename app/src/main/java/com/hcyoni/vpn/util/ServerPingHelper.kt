package com.hcyoni.vpn.util

import com.hcyoni.vpn.model.PanelServerItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

object ServerPingHelper {

    enum class PingQuality {
        EXCELLENT,
        GOOD,
        SLOW,
        OFFLINE
    }

    private data class CachedLatency(
        val pingMs: Long,
        val measuredAtMs: Long
    )

    private const val CACHE_TTL_MS = 20_000L
    private val pingCache = ConcurrentHashMap<String, CachedLatency>()

    fun getCachedPing(serverId: String): Long? {
        val entry = pingCache[serverId] ?: return null
        return if (System.currentTimeMillis() - entry.measuredAtMs <= CACHE_TTL_MS) {
            entry.pingMs
        } else {
            null
        }
    }

    fun clearCache() {
        pingCache.clear()
    }

    fun classifyQuality(pingMs: Long): PingQuality {
        return when {
            pingMs <= 0L -> PingQuality.OFFLINE
            pingMs <= 95L -> PingQuality.EXCELLENT
            pingMs <= 210L -> PingQuality.GOOD
            else -> PingQuality.SLOW
        }
    }

    fun formatPingLabel(pingMs: Long): String {
        return if (pingMs > 0L) "$pingMs ms" else "Sin resp."
    }

    suspend fun measureServerLatency(
        server: PanelServerItem,
        timeoutMs: Int = 2_400,
        forceRefresh: Boolean = false
    ): Long = withContext(Dispatchers.IO) {
        if (!forceRefresh) {
            getCachedPing(server.id)?.let { return@withContext it }
        }

        val candidates = buildProbeCandidates(server)
        var measured = -1L

        for ((idx, target) in candidates.withIndex()) {
            val stepTimeout = if (idx == 0) timeoutMs else minOf(timeoutMs, 1_600)
            val ms = probeTcpConnectMs(target.first, target.second, stepTimeout)
            if (ms > 0L) {
                measured = ms
                break
            }
        }

        pingCache[server.id] = CachedLatency(measured, System.currentTimeMillis())
        measured
    }

    suspend fun measureAllServers(
        servers: List<PanelServerItem>,
        timeoutMs: Int = 2_400,
        forceRefresh: Boolean = false,
        onServerMeasured: ((serverId: String, pingMs: Long) -> Unit)? = null
    ): Map<String, Long> = withContext(Dispatchers.IO) {
        if (servers.isEmpty()) return@withContext emptyMap()
        val semaphore = Semaphore(6)
        val out = ConcurrentHashMap<String, Long>()

        coroutineScope {
            servers.map { srv ->
                async {
                    semaphore.withPermit {
                        val ms = measureServerLatency(srv, timeoutMs, forceRefresh)
                        out[srv.id] = ms
                        onServerMeasured?.invoke(srv.id, ms)
                    }
                }
            }.awaitAll()
        }
        out.toMap()
    }

    fun findFastestServer(
        servers: List<PanelServerItem>,
        latencies: Map<String, Long>
    ): PanelServerItem? {
        return servers
            .mapNotNull { srv ->
                val ms = latencies[srv.id] ?: return@mapNotNull null
                if (ms > 0L) srv to ms else null
            }
            .minByOrNull { it.second }
            ?.first
    }

    private fun buildProbeCandidates(server: PanelServerItem): List<Pair<String, Int>> {
        val list = ArrayList<Pair<String, Int>>(1 + server.fallbackMethods.size)

        fun addTarget(rawProxyHost: String, proxyPort: Int, rawSshHost: String, sshPort: Int) {
            val useProxy = rawProxyHost.isNotBlank()
            val rawHost = if (useProxy) rawProxyHost else rawSshHost
            val port = if (useProxy) proxyPort else sshPort
            val firstHost = rawHost.split(';').firstOrNull()?.trim().orEmpty()
            if (firstHost.isNotEmpty() && port in 1..65535) {
                val pair = firstHost to port
                if (pair !in list) list.add(pair)
            }
        }

        addTarget(server.proxyHost, server.proxyPort, server.sshHost, server.sshPort)
        server.fallbackMethods.forEach { m ->
            addTarget(m.proxyHost, m.proxyPort, m.sshHost, m.sshPort)
        }
        return list
    }

    private fun probeTcpConnectMs(host: String, port: Int, timeoutMs: Int): Long {
        val addr = try {
            InetAddress.getByName(host)
        } catch (_: Exception) {
            return -1L
        }

        val socket = Socket(Proxy.NO_PROXY)
        return try {
            socket.tcpNoDelay = true
            val startNs = System.nanoTime()
            socket.connect(InetSocketAddress(addr, port), timeoutMs)
            ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
        } catch (_: Exception) {
            -1L
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }
}
