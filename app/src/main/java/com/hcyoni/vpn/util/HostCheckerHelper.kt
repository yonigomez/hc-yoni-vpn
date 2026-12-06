package com.hcyoni.vpn.util

import android.annotation.SuppressLint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

object HostCheckerHelper {

    enum class CdnProvider(val displayName: String, val shortTag: String) {
        CLOUDFLARE("Cloudflare", "CF"),
        CLOUDFRONT("AWS CloudFront", "CFront"),
        FASTLY("Fastly CDN", "Fastly"),
        AKAMAI("Akamai CDN", "Akamai"),
        GOOGLE("Google Cloud / Edge", "Google"),
        AZURE("Microsoft Azure CDN", "Azure"),
        BUNNY("BunnyCDN", "Bunny"),
        DIRECT("Directo / VPS / Otro", "Directo"),
        UNRESOLVED("Sin DNS / Inaccesible", "Sin DNS")
    }

    data class HostCheckResult(
        val host: String,
        val portTested: Int,
        val resolvedIps: List<String>,
        val primaryIp: String,
        val reverseDns: String,
        val cdnProvider: CdnProvider,
        val cdnReason: String,
        val httpStatus: Int,
        val httpStatusLine: String,
        val httpsStatus: Int,
        val httpsStatusLine: String,
        val latencyMs: Long,
        val serverHeader: String,
        val viaHeader: String,
        val tlsInfo: String,
        val headersPreview: String,
        val isReachable: Boolean,
        val errorMessage: String = ""
    ) {
        val isCdnMatch: Boolean
            get() = cdnProvider != CdnProvider.DIRECT && cdnProvider != CdnProvider.UNRESOLVED

        fun bestStatusCode(): Int = when {
            httpsStatus > 0 -> httpsStatus
            httpStatus > 0 -> httpStatus
            else -> 0
        }

        fun bestStatusText(): String = when {
            httpsStatus > 0 && httpStatus > 0 -> "HTTPS $httpsStatus • HTTP $httpStatus"
            httpsStatus > 0 -> "HTTPS $httpsStatus"
            httpStatus > 0 -> "HTTP $httpStatus"
            errorMessage.isNotBlank() -> errorMessage
            else -> "Sin respuesta"
        }

        fun recommendedPort(): Int = if (httpsStatus > 0) 443 else if (httpStatus > 0) 80 else portTested
    }

    private data class CidrBlock(
        val networkInt: Int,
        val maskInt: Int,
        val provider: CdnProvider
    )

    private data class ProbeOutcome(
        val statusCode: Int = 0,
        val statusLine: String = "",
        val latencyMs: Long = -1L,
        val headers: Map<String, List<String>> = emptyMap(),
        val tlsInfo: String = "",
        val certHosts: List<String> = emptyList(),
        val error: String = ""
    )

    private val IPV4_REGEX = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
    private val URL_REGEX = Regex("(?i)(?:https?://|//)([a-z0-9.-]+\\.[a-z]{2,})(?::\\d+)?")
    private val HOST_TOKEN_REGEX = Regex("(?i)\\b([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9-]{1,63})+\\.[a-z]{2,12})\\b")

    private val IGNORED_FILE_EXTENSIONS = setOf(
        "js", "mjs", "css", "map", "png", "jpg", "jpeg", "gif", "svg", "webp", "ico",
        "woff", "woff2", "ttf", "eot", "otf", "mp4", "webm", "mp3", "wav", "ogg",
        "pdf", "zip", "rar", "gz", "json", "xml", "txt", "html", "htm", "php", "asp", "aspx"
    )

    private val IGNORED_NOISE_HOSTS = setOf(
        "localhost", "127.0.0.1", "0.0.0.0", "w3.org", "www.w3.org",
        "schema.org", "schemas.android.com", "purl.org", "ns.adobe.com",
        "ogp.me", "gmpg.org", "xmlns.com"
    )

    private val MULTI_PART_SUFFIXES = setOf(
        "com.ar", "net.ar", "org.ar", "gob.ar", "edu.ar",
        "com.br", "net.br", "org.br", "gov.br",
        "com.mx", "org.mx", "gob.mx",
        "com.co", "org.co", "gov.co",
        "com.pe", "org.pe", "gob.pe",
        "com.cl", "gob.cl",
        "com.py", "com.uy", "com.bo", "com.ec", "com.ve",
        "co.uk", "org.uk", "ac.uk", "com.es", "org.es"
    )

    private val COMMON_SUBDOMAINS = listOf(
        "www", "m", "mobile", "cdn", "static", "assets", "img", "images", "media",
        "api", "app", "portal", "auth", "login", "sso", "ws", "wss", "cloud",
        "files", "store", "tienda", "shop", "pagos", "recarga", "ayuda", "blog"
    )

    private val KNOWN_CDN_CIDRS: List<CidrBlock> by lazy { buildKnownCidrBlocks() }

    private const val UA =
        "Mozilla/5.0 (Linux; Android 15; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"

    fun parseDirectTargets(rawInput: String): List<Pair<String, Int?>> {
        val tokens = rawInput
            .split(Regex("[\\r\\n,;\\s]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val seen = LinkedHashMap<String, Int?>()
        for (token in tokens) {
            val parsed = extractHostAndOptionalPort(token) ?: continue
            val host = parsed.first.lowercase(Locale.US)
            if (isGarbageHost(host)) continue
            if (!seen.containsKey(host)) {
                seen[host] = parsed.second
            }
        }
        return seen.entries.map { it.key to it.value }
    }

    suspend fun discoverHostsFromInput(
        rawInput: String,
        includeSubdomainDiscovery: Boolean,
        onStatus: ((String) -> Unit)? = null
    ): List<String> = withContext(Dispatchers.IO) {
        val tokens = rawInput
            .split(Regex("[\\r\\n,;\\s]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val discovered = LinkedHashSet<String>()

        for (token in tokens) {
            val parsed = extractHostAndOptionalPort(token) ?: continue
            val mainHost = parsed.first.lowercase(Locale.US)
            if (isGarbageHost(mainHost)) continue
            discovered.add(mainHost)

            if (isIpLiteral(mainHost)) continue

            val looksLikeUrl = token.startsWith("http://", ignoreCase = true) ||
                token.startsWith("https://", ignoreCase = true) ||
                token.contains("/")

            if (looksLikeUrl || includeSubdomainDiscovery) {
                onStatus?.invoke("Extrayendo enlaces de $mainHost...")
                val urlsToFetch = if (token.startsWith("http", ignoreCase = true)) {
                    listOf(token)
                } else {
                    listOf("https://$mainHost/", "http://$mainHost/")
                }

                for (urlStr in urlsToFetch) {
                    val found = fetchAndExtractPageHosts(urlStr)
                    found.forEach { h ->
                        if (!isGarbageHost(h)) discovered.add(h)
                    }
                    if (found.isNotEmpty() && !token.startsWith("http", ignoreCase = true)) {
                        break
                    }
                }
            }

            if (includeSubdomainDiscovery) {
                val root = extractRootDomain(mainHost)
                onStatus?.invoke("Buscando subdominios de $root...")
                val subs = discoverSubdomains(root)
                subs.forEach { s ->
                    if (!isGarbageHost(s)) discovered.add(s)
                }
            }
        }

        discovered.take(60)
    }

    suspend fun scanHosts(
        targets: List<Pair<String, Int?>>,
        proxyHost: String = "",
        proxyPort: Int = 80,
        concurrency: Int = 8,
        onHostScanned: (done: Int, total: Int, result: HostCheckResult) -> Unit
    ): List<HostCheckResult> = withContext(Dispatchers.IO) {
        if (targets.isEmpty()) return@withContext emptyList()
        val semaphore = Semaphore(concurrency.coerceIn(1, 16))
        val counter = AtomicInteger(0)
        val total = targets.size

        coroutineScope {
            targets.map { (host, customPort) ->
                async {
                    semaphore.withPermit {
                        val res = checkSingleHost(
                            rawHost = host,
                            customPort = customPort,
                            proxyHost = proxyHost.trim(),
                            proxyPort = proxyPort.coerceIn(1, 65535)
                        )
                        val done = counter.incrementAndGet()
                        onHostScanned(done, total, res)
                        res
                    }
                }
            }.awaitAll()
        }
    }

    suspend fun checkSingleHost(
        rawHost: String,
        customPort: Int? = null,
        proxyHost: String = "",
        proxyPort: Int = 80
    ): HostCheckResult = withContext(Dispatchers.IO) {
        val host = rawHost.trim().lowercase(Locale.US)
        val useProxy = proxyHost.isNotBlank()

        val resolvedAddrs = if (!isIpLiteral(host)) {
            withTimeoutOrNull(2_400L) {
                try {
                    InetAddress.getAllByName(host).toList()
                } catch (_: Exception) {
                    emptyList()
                }
            }.orEmpty()
        } else {
            try {
                listOf(InetAddress.getByName(host))
            } catch (_: Exception) {
                emptyList()
            }
        }

        val resolvedIps = resolvedAddrs.mapNotNull { it.hostAddress }.distinct()
        val primaryIp = resolvedIps.firstOrNull { it.contains('.') } ?: resolvedIps.firstOrNull().orEmpty()

        val reverseDns = if (primaryIp.isNotBlank()) {
            withTimeoutOrNull(900L) {
                try {
                    val addr = resolvedAddrs.firstOrNull { it.hostAddress == primaryIp }
                        ?: InetAddress.getByName(primaryIp)
                    val canon = addr.canonicalHostName?.trim().orEmpty()
                    if (canon.isNotEmpty() && canon != primaryIp && canon != host) canon else ""
                } catch (_: Exception) {
                    ""
                }
            }.orEmpty()
        } else {
            ""
        }

        val cidrMatch = detectProviderByIps(resolvedIps)

        if (resolvedIps.isEmpty() && !useProxy) {
            return@withContext HostCheckResult(
                host = host,
                portTested = customPort ?: 443,
                resolvedIps = emptyList(),
                primaryIp = "",
                reverseDns = "",
                cdnProvider = CdnProvider.UNRESOLVED,
                cdnReason = "No resuelve en DNS",
                httpStatus = 0,
                httpStatusLine = "",
                httpsStatus = 0,
                httpsStatusLine = "",
                latencyMs = -1L,
                serverHeader = "",
                viaHeader = "",
                tlsInfo = "",
                headersPreview = "",
                isReachable = false,
                errorMessage = "DNS no resuelto"
            )
        }

        coroutineScope {
            val probeTargetIp = primaryIp.ifBlank { host }

            val httpDeferred = if (customPort == null || customPort == 80 || customPort !in setOf(443, 8443)) {
                val p = if (customPort != null && customPort != 443) customPort else 80
                async {
                    if (useProxy) probeHttpViaProxy(host, p, proxyHost, proxyPort)
                    else probeHttpDirect(host, probeTargetIp, p)
                }
            } else {
                null
            }

            val httpsDeferred = if (customPort == null || customPort == 443 || customPort == 8443) {
                val p = if (customPort == 8443) 8443 else 443
                async {
                    if (useProxy) probeHttpsViaProxy(host, p, proxyHost, proxyPort)
                    else probeHttpsDirect(host, probeTargetIp, p)
                }
            } else {
                null
            }

            val httpRes = httpDeferred?.await() ?: ProbeOutcome()
            val httpsRes = httpsDeferred?.await() ?: ProbeOutcome()

            val mergedHeaders = LinkedHashMap<String, List<String>>()
            httpRes.headers.forEach { (k, v) -> mergedHeaders[k] = v }
            httpsRes.headers.forEach { (k, v) ->
                val cur = mergedHeaders[k].orEmpty()
                mergedHeaders[k] = (cur + v).distinct()
            }

            val (detectedProvider, reason) = classifyCdn(
                host = host,
                reverseDns = reverseDns,
                headers = mergedHeaders,
                certHosts = httpsRes.certHosts,
                cidrProvider = cidrMatch
            )

            val serverHeader = mergedHeaders["server"]?.firstOrNull().orEmpty()
            val viaHeader = mergedHeaders["via"]?.firstOrNull().orEmpty()
            val bestLatency = listOf(httpsRes.latencyMs, httpRes.latencyMs)
                .filter { it > 0L }
                .minOrNull() ?: -1L
            val reachable = httpRes.statusCode > 0 || httpsRes.statusCode > 0

            val previewLines = buildList {
                mergedHeaders["server"]?.firstOrNull()?.let { add("Server: $it") }
                mergedHeaders["via"]?.firstOrNull()?.let { add("Via: $it") }
                mergedHeaders["cf-ray"]?.firstOrNull()?.let { add("CF-RAY: $it") }
                mergedHeaders["x-amz-cf-id"]?.firstOrNull()?.let { add("X-Amz-Cf-Id: $it") }
                mergedHeaders["x-amz-cf-pop"]?.firstOrNull()?.let { add("X-Amz-Cf-Pop: $it") }
                mergedHeaders["x-cache"]?.firstOrNull()?.let { add("X-Cache: $it") }
                mergedHeaders["x-served-by"]?.firstOrNull()?.let { add("X-Served-By: $it") }
                mergedHeaders["location"]?.firstOrNull()?.let { add("Location: $it") }
            }

            val errText = if (!reachable) {
                httpsRes.error.ifBlank { httpRes.error }.ifBlank { "Tiempo agotado o cerrado" }
            } else {
                ""
            }

            HostCheckResult(
                host = host,
                portTested = customPort ?: if (httpsRes.statusCode > 0) 443 else 80,
                resolvedIps = resolvedIps,
                primaryIp = primaryIp,
                reverseDns = reverseDns,
                cdnProvider = detectedProvider,
                cdnReason = reason,
                httpStatus = httpRes.statusCode,
                httpStatusLine = httpRes.statusLine,
                httpsStatus = httpsRes.statusCode,
                httpsStatusLine = httpsRes.statusLine,
                latencyMs = bestLatency,
                serverHeader = serverHeader,
                viaHeader = viaHeader,
                tlsInfo = httpsRes.tlsInfo,
                headersPreview = previewLines.joinToString("\n"),
                isReachable = reachable,
                errorMessage = errText
            )
        }
    }

    private fun probeHttpDirect(hostHeader: String, connectHost: String, port: Int): ProbeOutcome {
        val sock = Socket(Proxy.NO_PROXY)
        return try {
            sock.tcpNoDelay = true
            sock.soTimeout = 3_200
            val t0 = System.nanoTime()
            sock.connect(InetSocketAddress(connectHost, port), 3_000)
            val rttMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)

            val req = "GET / HTTP/1.1\r\n" +
                "Host: $hostHeader\r\n" +
                "User-Agent: $UA\r\n" +
                "Accept: */*\r\n" +
                "Connection: close\r\n\r\n"
            sock.getOutputStream().apply {
                write(req.toByteArray(Charsets.ISO_8859_1))
                flush()
            }

            val (statusLine, statusCode, headers) = readHttpHeadResponse(sock.getInputStream())
            ProbeOutcome(
                statusCode = statusCode,
                statusLine = statusLine,
                latencyMs = rttMs,
                headers = headers
            )
        } catch (e: Exception) {
            ProbeOutcome(error = simplifySocketError(e))
        } finally {
            try {
                sock.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun probeHttpsDirect(hostHeader: String, connectHost: String, port: Int): ProbeOutcome {
        val raw = Socket(Proxy.NO_PROXY)
        var sslSock: SSLSocket? = null
        return try {
            raw.tcpNoDelay = true
            val t0 = System.nanoTime()
            raw.connect(InetSocketAddress(connectHost, port), 3_200)
            val tcpMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)

            val factory = createTrustAllSslSocketFactory()
            sslSock = factory.createSocket(raw, hostHeader, port, true) as SSLSocket
            if (!isIpLiteral(hostHeader)) {
                try {
                    val params = sslSock.sslParameters
                    params.serverNames = listOf(SNIHostName(hostHeader))
                    sslSock.sslParameters = params
                } catch (_: Exception) {
                }
            }
            sslSock.soTimeout = 3_500
            sslSock.startHandshake()

            val certHosts = extractCertHosts(sslSock)
            val proto = sslSock.session?.protocol.orEmpty()
            val tlsSummary = buildString {
                if (proto.isNotBlank()) append(proto)
                certHosts.firstOrNull()?.let { cn ->
                    if (isNotEmpty()) append(" • ")
                    append(cn)
                }
            }

            val req = "GET / HTTP/1.1\r\n" +
                "Host: $hostHeader\r\n" +
                "User-Agent: $UA\r\n" +
                "Accept: */*\r\n" +
                "Connection: close\r\n\r\n"
            sslSock.outputStream.apply {
                write(req.toByteArray(Charsets.ISO_8859_1))
                flush()
            }

            val (statusLine, statusCode, headers) = readHttpHeadResponse(sslSock.inputStream)
            ProbeOutcome(
                statusCode = statusCode,
                statusLine = statusLine,
                latencyMs = tcpMs,
                headers = headers,
                tlsInfo = tlsSummary,
                certHosts = certHosts
            )
        } catch (e: Exception) {
            ProbeOutcome(error = simplifySocketError(e))
        } finally {
            try {
                sslSock?.close()
            } catch (_: Exception) {
            }
            try {
                raw.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun probeHttpViaProxy(
        targetHost: String,
        targetPort: Int,
        proxyHost: String,
        proxyPort: Int
    ): ProbeOutcome {
        val sock = Socket(Proxy.NO_PROXY)
        return try {
            sock.tcpNoDelay = true
            sock.soTimeout = 3_500
            val t0 = System.nanoTime()
            sock.connect(InetSocketAddress(proxyHost, proxyPort), 3_200)
            val rttMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)

            val fullUrl = "http://$targetHost${if (targetPort == 80) "" else ":$targetPort"}/"
            val req = "GET $fullUrl HTTP/1.1\r\n" +
                "Host: $targetHost\r\n" +
                "User-Agent: $UA\r\n" +
                "Proxy-Connection: close\r\n" +
                "Connection: close\r\n\r\n"
            sock.getOutputStream().apply {
                write(req.toByteArray(Charsets.ISO_8859_1))
                flush()
            }

            val (statusLine, statusCode, headers) = readHttpHeadResponse(sock.getInputStream())
            ProbeOutcome(
                statusCode = statusCode,
                statusLine = statusLine,
                latencyMs = rttMs,
                headers = headers
            )
        } catch (e: Exception) {
            ProbeOutcome(error = simplifySocketError(e))
        } finally {
            try {
                sock.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun probeHttpsViaProxy(
        targetHost: String,
        targetPort: Int,
        proxyHost: String,
        proxyPort: Int
    ): ProbeOutcome {
        val raw = Socket(Proxy.NO_PROXY)
        var sslSock: SSLSocket? = null
        return try {
            raw.tcpNoDelay = true
            raw.soTimeout = 3_500
            val t0 = System.nanoTime()
            raw.connect(InetSocketAddress(proxyHost, proxyPort), 3_200)
            val rttMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)

            val connectReq = "CONNECT $targetHost:$targetPort HTTP/1.1\r\n" +
                "Host: $targetHost:$targetPort\r\n" +
                "Proxy-Connection: Keep-Alive\r\n\r\n"
            raw.getOutputStream().apply {
                write(connectReq.toByteArray(Charsets.ISO_8859_1))
                flush()
            }

            val (connLine, connCode, connHeaders) = readHttpHeadResponse(raw.getInputStream())
            if (connCode != 200) {
                return ProbeOutcome(
                    statusCode = connCode,
                    statusLine = connLine,
                    latencyMs = rttMs,
                    headers = connHeaders
                )
            }

            val factory = createTrustAllSslSocketFactory()
            sslSock = factory.createSocket(raw, targetHost, targetPort, true) as SSLSocket
            if (!isIpLiteral(targetHost)) {
                try {
                    val params = sslSock.sslParameters
                    params.serverNames = listOf(SNIHostName(targetHost))
                    sslSock.sslParameters = params
                } catch (_: Exception) {
                }
            }
            sslSock.soTimeout = 3_500
            sslSock.startHandshake()

            val certHosts = extractCertHosts(sslSock)
            val req = "GET / HTTP/1.1\r\n" +
                "Host: $targetHost\r\n" +
                "User-Agent: $UA\r\n" +
                "Connection: close\r\n\r\n"
            sslSock.outputStream.apply {
                write(req.toByteArray(Charsets.ISO_8859_1))
                flush()
            }

            val (statusLine, statusCode, headers) = readHttpHeadResponse(sslSock.inputStream)
            ProbeOutcome(
                statusCode = statusCode,
                statusLine = statusLine,
                latencyMs = rttMs,
                headers = headers,
                tlsInfo = "${sslSock.session?.protocol.orEmpty()} (Proxy CONNECT 200)",
                certHosts = certHosts
            )
        } catch (e: Exception) {
            ProbeOutcome(error = simplifySocketError(e))
        } finally {
            try {
                sslSock?.close()
            } catch (_: Exception) {
            }
            try {
                raw.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun readHttpHeadResponse(input: InputStream): Triple<String, Int, Map<String, List<String>>> {
        val statusLine = readLineCrlf(input) ?: return Triple("", 0, emptyMap())
        val statusCode = statusLine.split(Regex("\\s+")).getOrNull(1)?.toIntOrNull() ?: 0
        val headers = LinkedHashMap<String, MutableList<String>>()
        var count = 0
        while (count < 64) {
            val line = readLineCrlf(input) ?: break
            if (line.isEmpty()) break
            count++
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key = line.substring(0, colon).trim().lowercase(Locale.US)
                val value = line.substring(colon + 1).trim()
                headers.getOrPut(key) { mutableListOf() }.add(value)
            }
        }
        return Triple(statusLine, statusCode, headers)
    }

    private fun readLineCrlf(input: InputStream): String? {
        val buf = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (buf.size() == 0) null else buf.toString(Charsets.ISO_8859_1.name())
            }
            if (b == '\n'.code) {
                val bytes = buf.toByteArray()
                val len = if (bytes.isNotEmpty() && bytes[bytes.size - 1] == '\r'.code.toByte()) {
                    bytes.size - 1
                } else {
                    bytes.size
                }
                return String(bytes, 0, len, Charsets.ISO_8859_1)
            }
            if (buf.size() < 8_192) {
                buf.write(b)
            } else {
                return String(buf.toByteArray(), Charsets.ISO_8859_1)
            }
        }
    }

    private fun extractCertHosts(sslSocket: SSLSocket): List<String> {
        val out = LinkedHashSet<String>()
        try {
            val cert = sslSocket.session?.peerCertificates?.firstOrNull() as? X509Certificate ?: return emptyList()
            val dn = cert.subjectX500Principal?.name.orEmpty()
            Regex("CN=([^,]+)", RegexOption.IGNORE_CASE).find(dn)?.groupValues?.getOrNull(1)?.trim()?.let {
                out.add(it)
            }
            cert.subjectAlternativeNames?.forEach { entry ->
                if (entry.size >= 2 && (entry[0] as? Int) == 2) {
                    val dnsName = (entry[1] as? String)?.trim().orEmpty()
                    if (dnsName.isNotEmpty()) out.add(dnsName)
                }
            }
        } catch (_: Exception) {
        }
        return out.toList()
    }

    private fun classifyCdn(
        host: String,
        reverseDns: String,
        headers: Map<String, List<String>>,
        certHosts: List<String>,
        cidrProvider: CdnProvider?
    ): Pair<CdnProvider, String> {
        val server = headers["server"]?.joinToString(" ").orEmpty().lowercase(Locale.US)
        val via = headers["via"]?.joinToString(" ").orEmpty().lowercase(Locale.US)
        val xCache = headers["x-cache"]?.joinToString(" ").orEmpty().lowercase(Locale.US)
        val xServedBy = headers["x-served-by"]?.joinToString(" ").orEmpty().lowercase(Locale.US)
        val reportTo = headers["report-to"]?.joinToString(" ").orEmpty().lowercase(Locale.US)
        val nel = headers["nel"]?.joinToString(" ").orEmpty().lowercase(Locale.US)
        val altSvc = headers["alt-svc"]?.joinToString(" ").orEmpty().lowercase(Locale.US)
        val allCertText = certHosts.joinToString(" ").lowercase(Locale.US)
        val ptrLower = reverseDns.lowercase(Locale.US)

        val cfHeaderHit = headers.containsKey("cf-ray") ||
            headers.containsKey("cf-cache-status") ||
            headers.containsKey("cf-edge-cache") ||
            headers.containsKey("cf-connecting-ip") ||
            server.contains("cloudflare") ||
            reportTo.contains("cloudflare") ||
            nel.contains("cf-nel")
        if (cfHeaderHit) {
            val reason = if (cidrProvider == CdnProvider.CLOUDFLARE) "Header CF + IP CIDR" else "Header Cloudflare"
            return CdnProvider.CLOUDFLARE to reason
        }

        val cfrontHeaderHit = headers.containsKey("x-amz-cf-id") ||
            headers.containsKey("x-amz-cf-pop") ||
            server.contains("cloudfront") ||
            via.contains("cloudfront") ||
            xCache.contains("cloudfront")
        if (cfrontHeaderHit) {
            val reason = if (cidrProvider == CdnProvider.CLOUDFRONT) "Header CFront + IP CIDR" else "Header CloudFront"
            return CdnProvider.CLOUDFRONT to reason
        }

        val fastlyHeaderHit = headers.containsKey("x-fastly-request-id") ||
            headers.containsKey("fastly-debug-digest") ||
            headers.containsKey("fastly-restarts") ||
            server.contains("fastly") ||
            (xServedBy.contains("cache-") && (via.contains("varnish") || headers.containsKey("x-timer")))
        if (fastlyHeaderHit) {
            return CdnProvider.FASTLY to "Header Fastly"
        }

        val akamaiHeaderHit = headers.keys.any { it.startsWith("x-akamai") || it.startsWith("akamai-") } ||
            server.contains("akamai") ||
            xCache.contains("akamai")
        if (akamaiHeaderHit) {
            return CdnProvider.AKAMAI to "Header Akamai"
        }

        val azureHeaderHit = headers.containsKey("x-azure-ref") ||
            headers.containsKey("x-fd-int-roxy-purgeid") ||
            server.contains("azure")
        if (azureHeaderHit) {
            return CdnProvider.AZURE to "Header Azure"
        }

        val bunnyHeaderHit = headers.containsKey("cdn-pullzone") ||
            headers.containsKey("cdn-uid") ||
            server.contains("bunnycdn")
        if (bunnyHeaderHit) {
            return CdnProvider.BUNNY to "Header BunnyCDN"
        }

        val googleHeaderHit = server in setOf("gws", "esf", "ghs", "gfe", "uploadserver") ||
            server.contains("google") ||
            via.contains("1.1 google") ||
            (altSvc.contains("quic") && ptrLower.endsWith("1e100.net"))
        if (googleHeaderHit) {
            return CdnProvider.GOOGLE to "Header Google"
        }

        if (cidrProvider != null) {
            return cidrProvider to "Rango IP oficial"
        }

        when {
            host.endsWith(".cloudfront.net") || ptrLower.endsWith(".cloudfront.net") || allCertText.contains("cloudfront.net") ->
                return CdnProvider.CLOUDFRONT to "Dominio / Cert CloudFront"

            host.contains("cloudflare") || ptrLower.contains("cloudflare") || allCertText.contains("cloudflaressl") || allCertText.contains("cloudflare") ->
                return CdnProvider.CLOUDFLARE to "Dominio / Cert Cloudflare"

            host.endsWith(".fastly.net") || ptrLower.contains("fastly") || allCertText.contains("fastly") ->
                return CdnProvider.FASTLY to "Dominio / Cert Fastly"

            host.contains("akamai") || ptrLower.contains("akamai") || allCertText.contains("akamai") || allCertText.contains("edgekey.net") || allCertText.contains("edgesuite.net") ->
                return CdnProvider.AKAMAI to "Dominio / Cert Akamai"

            ptrLower.endsWith(".1e100.net") || ptrLower.contains("googleusercontent") || allCertText.contains("google") ->
                return CdnProvider.GOOGLE to "PTR / Cert Google"

            host.endsWith(".azureedge.net") || host.endsWith(".azurefd.net") || ptrLower.contains("azure") ->
                return CdnProvider.AZURE to "Dominio / PTR Azure"

            host.endsWith(".b-cdn.net") || ptrLower.contains("bunny") ->
                return CdnProvider.BUNNY to "Dominio BunnyCDN"
        }

        val directServer = server.ifBlank { "Servidor directo / VPS" }
        return CdnProvider.DIRECT to directServer
    }

    private fun fetchAndExtractPageHosts(urlString: String): List<String> {
        val found = LinkedHashSet<String>()
        var currentUrl = urlString
        var hops = 0

        while (hops < 4) {
            hops++
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    requestMethod = "GET"
                    connectTimeout = 4_500
                    readTimeout = 5_500
                    setRequestProperty("User-Agent", UA)
                    setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
                }

                val code = conn.responseCode
                conn.headerFields.forEach { (key, values) ->
                    val k = key?.lowercase(Locale.US).orEmpty()
                    if (k == "location" || k == "content-security-policy" || k == "content-security-policy-report-only") {
                        values?.forEach { v ->
                            extractHostsFromText(v).forEach { found.add(it) }
                        }
                    }
                }

                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location")?.trim().orEmpty()
                    if (loc.isEmpty()) break
                    val nextUri = try {
                        URI(currentUrl).resolve(loc).toString()
                    } catch (_: Exception) {
                        break
                    }
                    extractHostAndOptionalPort(nextUri)?.first?.let { found.add(it.lowercase(Locale.US)) }
                    currentUrl = nextUri
                    continue
                }

                val stream = if (code in 200..399) conn.inputStream else conn.errorStream
                if (stream != null) {
                    val body = readLimitedText(stream, maxBytes = 400_000)
                    extractHostsFromText(body).forEach { found.add(it) }
                }
                break
            } catch (_: Exception) {
                break
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Exception) {
                }
            }
        }
        return found.toList()
    }

    private fun extractHostsFromText(text: String): List<String> {
        val out = LinkedHashSet<String>()
        URL_REGEX.findAll(text).forEach { m ->
            val h = m.groupValues[1].trim().lowercase(Locale.US)
            if (!isGarbageHost(h)) out.add(h)
        }
        HOST_TOKEN_REGEX.findAll(text).forEach { m ->
            val h = m.groupValues[1].trim().lowercase(Locale.US)
            val tld = h.substringAfterLast('.')
            if (tld !in IGNORED_FILE_EXTENSIONS && !isGarbageHost(h)) {
                out.add(h)
            }
        }
        return out.toList()
    }

    private suspend fun discoverSubdomains(rootDomain: String): List<String> = coroutineScope {
        val found = LinkedHashSet<String>()

        val crtTask = async {
            withTimeoutOrNull(3_200L) {
                fetchSubdomainsFromCrtSh(rootDomain)
            }.orEmpty()
        }

        val commonSemaphore = Semaphore(10)
        val probeTasks = COMMON_SUBDOMAINS.map { sub ->
            val candidate = "$sub.$rootDomain"
            async {
                commonSemaphore.withPermit {
                    withTimeoutOrNull(1_100L) {
                        try {
                            InetAddress.getByName(candidate)
                            candidate
                        } catch (_: Exception) {
                            null
                        }
                    }
                }
            }
        }

        crtTask.await().forEach { found.add(it) }
        probeTasks.awaitAll().filterNotNull().forEach { found.add(it) }
        found.toList()
    }

    private fun fetchSubdomainsFromCrtSh(rootDomain: String): List<String> {
        var conn: HttpURLConnection? = null
        return try {
            val q = URLEncoder.encode("%.$rootDomain", "UTF-8")
            val url = "https://crt.sh/?q=$q&output=json"
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 2_800
                readTimeout = 3_000
                setRequestProperty("User-Agent", UA)
            }
            if (conn.responseCode !in 200..299) return emptyList()
            val json = readLimitedText(conn.inputStream, 300_000)
            val arr = JSONArray(json)
            val out = LinkedHashSet<String>()
            for (i in 0 until minOf(arr.length(), 80)) {
                val obj = arr.optJSONObject(i) ?: continue
                val names = obj.optString("name_value", "")
                names.split('\n').forEach { raw ->
                    val clean = raw.trim().removePrefix("*.").lowercase(Locale.US)
                    if (clean.endsWith(".$rootDomain") && !clean.contains('*') && !isGarbageHost(clean)) {
                        out.add(clean)
                    }
                }
                if (out.size >= 30) break
            }
            out.toList()
        } catch (_: Exception) {
            emptyList()
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun readLimitedText(input: InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8_192)
        var total = 0
        while (total < maxBytes) {
            val n = input.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun extractHostAndOptionalPort(raw: String): Pair<String, Int?>? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        val withScheme = if (trimmed.contains("://")) trimmed else "http://$trimmed"
        val uri = try {
            URI(withScheme)
        } catch (_: Exception) {
            null
        }
        if (uri != null && !uri.host.isNullOrBlank()) {
            val port = if (uri.port in 1..65535) uri.port else null
            return uri.host.trim().trimEnd('.') to port
        }

        val noPath = trimmed.substringBefore('/').substringBefore('?').substringBefore('#')
        val hostPart = noPath.substringBefore(':')
        val portPart = noPath.substringAfter(':', "").toIntOrNull()?.takeIf { it in 1..65535 }
        return if (hostPart.isNotBlank() && hostPart.contains('.')) {
            hostPart.trimEnd('.') to portPart
        } else {
            null
        }
    }

    private fun extractRootDomain(host: String): String {
        val parts = host.split('.').filter { it.isNotBlank() }
        if (parts.size <= 2) return host
        val lastTwo = "${parts[parts.size - 2]}.${parts[parts.size - 1]}"
        return if (lastTwo in MULTI_PART_SUFFIXES && parts.size >= 3) {
            "${parts[parts.size - 3]}.$lastTwo"
        } else {
            lastTwo
        }
    }

    private fun isGarbageHost(host: String): Boolean {
        if (host.isBlank() || host.length > 253) return true
        if (host in IGNORED_NOISE_HOSTS) return true
        if (host.startsWith('.') || host.endsWith('.')) return true
        if (!host.contains('.')) return true
        if (isIpLiteral(host)) return false
        val tld = host.substringAfterLast('.')
        if (tld.length < 2 || tld in IGNORED_FILE_EXTENSIONS) return true
        return false
    }

    private fun isIpLiteral(host: String): Boolean {
        return IPV4_REGEX.matches(host) || host.contains(':')
    }

    private fun detectProviderByIps(ips: List<String>): CdnProvider? {
        for (ip in ips) {
            val ipInt = ipv4ToInt(ip) ?: continue
            for (cidr in KNOWN_CDN_CIDRS) {
                if ((ipInt and cidr.maskInt) == cidr.networkInt) {
                    return cidr.provider
                }
            }
        }
        return null
    }

    private fun ipv4ToInt(ip: String): Int? {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return null
        var acc = 0
        for (p in parts) {
            val v = p.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            acc = (acc shl 8) or v
        }
        return acc
    }

    private fun parseCidr(cidr: String, provider: CdnProvider): CidrBlock? {
        val parts = cidr.split('/')
        if (parts.size != 2) return null
        val ipInt = ipv4ToInt(parts[0]) ?: return null
        val prefix = parts[1].toIntOrNull() ?: return null
        if (prefix !in 1..32) return null
        val mask = -1 shl (32 - prefix)
        return CidrBlock(ipInt and mask, mask, provider)
    }

    private fun buildKnownCidrBlocks(): List<CidrBlock> {
        val list = ArrayList<CidrBlock>(96)
        val cloudflareCidrs = listOf(
            "173.245.48.0/20", "103.21.244.0/22", "103.22.200.0/22", "103.31.4.0/22",
            "141.101.64.0/18", "108.162.192.0/18", "190.93.240.0/20", "188.114.96.0/20",
            "197.234.240.0/22", "198.41.128.0/17", "162.158.0.0/15", "104.16.0.0/13",
            "104.24.0.0/14", "172.64.0.0/13", "131.0.72.0/22"
        )
        val cloudfrontCidrs = listOf(
            "3.160.0.0/14", "3.164.0.0/18", "3.166.0.0/15", "3.172.0.0/18",
            "13.32.0.0/15", "13.35.0.0/16", "13.224.0.0/14", "13.249.0.0/16",
            "15.158.0.0/16", "18.64.0.0/14", "18.154.0.0/15", "18.160.0.0/15",
            "18.164.0.0/15", "18.172.0.0/15", "18.238.0.0/15", "18.244.0.0/15",
            "52.46.0.0/18", "52.82.128.0/19", "52.84.0.0/15", "52.124.128.0/17",
            "52.222.128.0/17", "54.182.0.0/16", "54.192.0.0/16", "54.230.0.0/17",
            "54.230.128.0/18", "54.230.200.0/21", "54.230.208.0/20", "54.230.224.0/19",
            "54.239.128.0/18", "54.239.192.0/19", "54.240.128.0/18",
            "64.252.64.0/18", "64.252.128.0/18", "65.8.0.0/16", "65.9.0.0/17",
            "65.9.128.0/18", "70.132.0.0/18", "71.152.0.0/17", "99.84.0.0/16",
            "99.86.0.0/16", "108.138.0.0/15", "108.156.0.0/14", "130.176.0.0/17",
            "130.176.128.0/18", "130.176.192.0/19", "130.176.224.0/20",
            "143.204.0.0/16", "144.220.0.0/16", "204.246.164.0/22", "204.246.168.0/22",
            "204.246.176.0/20", "205.251.200.0/21", "205.251.208.0/20",
            "205.251.249.0/24", "205.251.250.0/23", "205.251.252.0/23", "205.251.254.0/24",
            "216.137.32.0/19"
        )
        val fastlyCidrs = listOf(
            "23.235.32.0/20", "43.249.72.0/22", "103.244.50.0/24", "103.245.222.0/23",
            "103.245.224.0/24", "104.156.80.0/20", "140.248.64.0/18", "140.248.128.0/17",
            "146.75.0.0/17", "151.101.0.0/16", "157.52.64.0/18", "167.82.0.0/17",
            "167.82.128.0/20", "167.82.160.0/20", "167.82.224.0/20", "172.111.64.0/18",
            "185.31.16.0/22", "199.27.72.0/21", "199.232.0.0/16"
        )

        cloudflareCidrs.forEach { parseCidr(it, CdnProvider.CLOUDFLARE)?.let(list::add) }
        cloudfrontCidrs.forEach { parseCidr(it, CdnProvider.CLOUDFRONT)?.let(list::add) }
        fastlyCidrs.forEach { parseCidr(it, CdnProvider.FASTLY)?.let(list::add) }
        return list
    }

    private fun simplifySocketError(e: Exception): String {
        val msg = e.message?.lowercase(Locale.US).orEmpty()
        return when {
            msg.contains("timed out") || msg.contains("timeout") -> "Timeout"
            msg.contains("refused") -> "Puerto cerrado"
            msg.contains("handshake") || msg.contains("ssl") -> "Fallo TLS"
            else -> "Sin respuesta"
        }
    }

    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private fun createTrustAllSslSocketFactory(): SSLSocketFactory {
        val trustAll = arrayOf<TrustManager>(
            object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
        )
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, trustAll, SecureRandom())
        return ctx.socketFactory
    }
}
