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
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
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
import java.util.concurrent.ConcurrentHashMap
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

    enum class CopyExportMode {
        ALL_SCANNED,
        CDN_ONLY,
        CLOUDFLARE_ONLY,
        CLOUDFRONT_ONLY,
        ACTIVE_ONLY,
        CURRENT_FILTER,
        ROTATE_FORMAT,
        FULL_REPORT
    }

    data class GeneratedPayload(
        val title: String,
        val subtitle: String,
        val payload: String,
        val recommendedTls: Boolean,
        val recommendedPort: Int
    )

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
        val openPorts: List<Int>,
        val standardPortsText: String,
        val countryInfo: String,
        val companyInfo: String,
        val compatibilityNote: String,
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
            openPorts.isNotEmpty() -> "TCP abierto (${openPorts.joinToString(",")})"
            errorMessage.isNotBlank() -> errorMessage
            else -> "Sin respuesta"
        }

        fun recommendedPort(): Int = when {
            httpsStatus > 0 || 443 in openPorts -> 443
            httpStatus > 0 || 80 in openPorts -> 80
            openPorts.isNotEmpty() -> openPorts.first()
            else -> portTested
        }

        fun portsSummaryText(): String {
            return if (openPorts.isNotEmpty()) {
                "Abiertos: ${openPorts.joinToString(", ")}  •  Estándar: $standardPortsText"
            } else {
                "Estándar: $standardPortsText"
            }
        }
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

    private data class GeoIpEntry(
        val country: String,
        val countryCode: String,
        val isp: String,
        val org: String
    )

    private val IPV4_REGEX = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
    private val URL_REGEX = Regex("(?i)(?:https?://|//)([a-z0-9.-]+\\.[a-z]{2,})(?::\\d+)?")
    private val HOST_TOKEN_REGEX = Regex("(?i)\\b([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9-]{1,63})+\\.[a-z]{2,12})\\b")
    private val geoIpCache = ConcurrentHashMap<String, GeoIpEntry>()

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

    private val POP_COUNTRY_MAP = mapOf(
        "EZE" to "🇦🇷 Argentina (EZE)",
        "COR" to "🇦🇷 Argentina (COR)",
        "GRU" to "🇧🇷 Brasil (GRU)",
        "GIG" to "🇧🇷 Brasil (GIG)",
        "FOR" to "🇧🇷 Brasil (FOR)",
        "CWB" to "🇧🇷 Brasil (CWB)",
        "POA" to "🇧🇷 Brasil (POA)",
        "SCL" to "🇨🇱 Chile (SCL)",
        "BOG" to "🇨🇴 Colombia (BOG)",
        "MDE" to "🇨🇴 Colombia (MDE)",
        "LIM" to "🇵🇪 Perú (LIM)",
        "MEX" to "🇲🇽 México (MEX)",
        "QRO" to "🇲🇽 México (QRO)",
        "GDL" to "🇲🇽 México (GDL)",
        "UIO" to "🇪🇨 Ecuador (UIO)",
        "GYE" to "🇪🇨 Ecuador (GYE)",
        "ASU" to "🇵🇾 Paraguay (ASU)",
        "MVD" to "🇺🇾 Uruguay (MVD)",
        "VVI" to "🇧🇴 Bolivia (VVI)",
        "CCS" to "🇻🇪 Venezuela (CCS)",
        "PTY" to "🇵🇦 Panamá (PTY)",
        "MAD" to "🇪🇸 España (MAD)",
        "BCN" to "🇪🇸 España (BCN)",
        "MIA" to "🇺🇸 EE.UU. (MIA)",
        "IAD" to "🇺🇸 EE.UU. (IAD)",
        "EWR" to "🇺🇸 EE.UU. (EWR)",
        "DFW" to "🇺🇸 EE.UU. (DFW)",
        "ATL" to "🇺🇸 EE.UU. (ATL)",
        "ORD" to "🇺🇸 EE.UU. (ORD)",
        "LAX" to "🇺🇸 EE.UU. (LAX)",
        "SJC" to "🇺🇸 EE.UU. (SJC)",
        "SEA" to "🇺🇸 EE.UU. (SEA)",
        "YYZ" to "🇨🇦 Canadá (YYZ)",
        "LHR" to "🇬🇧 Reino Unido (LHR)",
        "FRA" to "🇩🇪 Alemania (FRA)",
        "CDG" to "🇫🇷 Francia (CDG)",
        "AMS" to "🇳🇱 Países Bajos (AMS)"
    )

    private val TLD_COUNTRY_MAP = mapOf(
        "ar" to "🇦🇷 Argentina",
        "br" to "🇧🇷 Brasil",
        "mx" to "🇲🇽 México",
        "co" to "🇨🇴 Colombia",
        "pe" to "🇵🇪 Perú",
        "cl" to "🇨🇱 Chile",
        "py" to "🇵🇾 Paraguay",
        "uy" to "🇺🇾 Uruguay",
        "bo" to "🇧🇴 Bolivia",
        "ec" to "🇪🇨 Ecuador",
        "ve" to "🇻🇪 Venezuela",
        "pa" to "🇵🇦 Panamá",
        "cr" to "🇨🇷 Costa Rica",
        "gt" to "🇬🇹 Guatemala",
        "sv" to "🇸🇻 El Salvador",
        "hn" to "🇭🇳 Honduras",
        "ni" to "🇳🇮 Nicaragua",
        "do" to "🇩🇴 Rep. Dominicana",
        "es" to "🇪🇸 España",
        "us" to "🇺🇸 Estados Unidos",
        "uk" to "🇬🇧 Reino Unido",
        "de" to "🇩🇪 Alemania",
        "fr" to "🇫🇷 Francia",
        "ca" to "🇨🇦 Canadá"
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
            val inferredCountry = inferCountryFromTld(host) ?: "Global / Desconocido"
            val inferredCompany = inferBrandOrCarrier(host, reverseDns, null, cidrMatch ?: CdnProvider.UNRESOLVED)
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
                openPorts = emptyList(),
                standardPortsText = "80, 443",
                countryInfo = inferredCountry,
                companyInfo = inferredCompany,
                compatibilityNote = "Sin resolución DNS en tu red actual",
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

            val geoDeferred = if (primaryIp.isNotBlank()) {
                async { lookupGeoIpCached(primaryIp) }
            } else {
                null
            }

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

            val portsToCheck = buildList {
                if (customPort != null) add(customPort)
                addAll(listOf(80, 443, 8080, 8443))
                if (cidrMatch == CdnProvider.CLOUDFLARE) {
                    addAll(listOf(2052, 2082, 2083, 2087))
                }
            }.distinct()

            val extraPortsDeferred = if (!useProxy && probeTargetIp.isNotBlank()) {
                async { probeOpenPorts(probeTargetIp, portsToCheck) }
            } else {
                null
            }

            val httpRes = httpDeferred?.await() ?: ProbeOutcome()
            val httpsRes = httpsDeferred?.await() ?: ProbeOutcome()
            val geoData = geoDeferred?.await()
            val probedPorts = extraPortsDeferred?.await().orEmpty().toMutableSet()

            if (httpRes.statusCode > 0) probedPorts.add(if (customPort != null && customPort != 443) customPort else 80)
            if (httpsRes.statusCode > 0) probedPorts.add(if (customPort == 8443) 8443 else 443)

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

            val openPortsSorted = probedPorts.sorted()
            val standardPorts = standardPortsForProvider(detectedProvider)

            val popCode = extractEdgePopCode(mergedHeaders, reverseDns)
            val countryText = buildCountrySummary(host, popCode, geoData)
            val companyText = inferBrandOrCarrier(host, reverseDns, geoData, detectedProvider)
            val compatNote = buildCompatibilityAdvice(host, detectedProvider, openPortsSorted, httpRes.statusCode, httpsRes.statusCode)

            val serverHeader = mergedHeaders["server"]?.firstOrNull().orEmpty()
            val viaHeader = mergedHeaders["via"]?.firstOrNull().orEmpty()
            val bestLatency = listOf(httpsRes.latencyMs, httpRes.latencyMs)
                .filter { it > 0L }
                .minOrNull() ?: -1L
            val reachable = httpRes.statusCode > 0 || httpsRes.statusCode > 0 || openPortsSorted.isNotEmpty()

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
                openPorts = openPortsSorted,
                standardPortsText = standardPorts,
                countryInfo = countryText,
                companyInfo = companyText,
                compatibilityNote = compatNote,
                serverHeader = serverHeader,
                viaHeader = viaHeader,
                tlsInfo = httpsRes.tlsInfo,
                headersPreview = previewLines.joinToString("\n"),
                isReachable = reachable,
                errorMessage = errText
            )
        }
    }

    fun buildPayloadsForHost(res: HostCheckResult): List<GeneratedPayload> {
        val h = res.host
        val has443 = 443 in res.openPorts || res.httpsStatus > 0
        val has80 = 80 in res.openPorts || res.httpStatus > 0

        val list = mutableListOf<GeneratedPayload>()

        when (res.cdnProvider) {
            CdnProvider.CLOUDFLARE -> {
                list.add(
                    GeneratedPayload(
                        title = "1. Cloudflare WebSocket Directo (80 / 8080)",
                        subtitle = "Ideal para VPS detrás de Cloudflare con puerto 80/8080",
                        payload = "GET / HTTP/1.1[crlf]Host: $h[crlf]Upgrade: websocket[crlf]Connection: Upgrade[crlf][crlf]",
                        recommendedTls = false,
                        recommendedPort = if (has80) 80 else 8080
                    )
                )
                list.add(
                    GeneratedPayload(
                        title = "2. Cloudflare SSL/TLS + WebSocket (443)",
                        subtitle = "Activa SSL/TLS con SNI '$h' y conecta por puerto 443",
                        payload = "GET wss://$h/ HTTP/1.1[crlf]Host: [host][crlf]Upgrade: websocket[crlf]Connection: Upgrade[crlf][crlf]",
                        recommendedTls = true,
                        recommendedPort = 443
                    )
                )
                list.add(
                    GeneratedPayload(
                        title = "3. Bug Host + Split (Cloudflare CDN)",
                        subtitle = "Inyecta primero el host '$h' y luego abre WebSocket hacia tu VPS",
                        payload = "GET / HTTP/1.1[crlf]Host: $h[crlf][crlf][split]GET / HTTP/1.1[crlf]Host: [host][crlf]Upgrade: websocket[crlf]Connection: Upgrade[crlf][crlf]",
                        recommendedTls = false,
                        recommendedPort = 80
                    )
                )
                list.add(
                    GeneratedPayload(
                        title = "4. Proxy + Delay Split Anti-Bloqueo",
                        subtitle = "Divide la cabecera con pausa de 200ms para operadoras estrictas",
                        payload = "GET / HTTP/1.1[crlf]Host: $h[crlf]User-Agent: [ua][crlf]Connection: Keep-Alive[crlf][crlf][delay_split]GET / HTTP/1.1[crlf]Host: [host][crlf]Upgrade: websocket[crlf]Connection: Upgrade[crlf][crlf]",
                        recommendedTls = false,
                        recommendedPort = 80
                    )
                )
            }

            CdnProvider.CLOUDFRONT -> {
                list.add(
                    GeneratedPayload(
                        title = "1. CloudFront WebSocket (Puerto 80)",
                        subtitle = "Usa tu distribución CloudFront como Proxy HTTP en puerto 80",
                        payload = "GET / HTTP/1.1[crlf]Host: [host][crlf]Upgrade: websocket[crlf]Connection: Upgrade[crlf][crlf]",
                        recommendedTls = false,
                        recommendedPort = 80
                    )
                )
                list.add(
                    GeneratedPayload(
                        title = "2. CloudFront Bug Host + Delay Split",
                        subtitle = "Recomendado para operadoras sin recarga (conecta '$h' + split)",
                        payload = "GET / HTTP/1.1[crlf]Host: $h[crlf]Connection: Keep-Alive[crlf][crlf][delay_split]GET / HTTP/1.1[crlf]Host: [host][crlf]Upgrade: websocket[crlf]Connection: Upgrade[crlf][crlf]",
                        recommendedTls = false,
                        recommendedPort = 80
                    )
                )
                list.add(
                    GeneratedPayload(
                        title = "3. CloudFront SSL/TLS + WebSocket (443)",
                        subtitle = "Usa '$h' como SNI TLS y túnel WebSocket sobre 443",
                        payload = "GET wss://[host]/ HTTP/1.1[crlf]Host: $h[crlf]Upgrade: websocket[crlf]Connection: Upgrade[crlf][crlf]",
                        recommendedTls = true,
                        recommendedPort = 443
                    )
                )
                list.add(
                    GeneratedPayload(
                        title = "4. CloudFront GET + CONNECT Híbrido",
                        subtitle = "Alternativa clásica cuando HTTP WS directo devuelve 403/502",
                        payload = "GET / HTTP/1.1[crlf]Host: $h[crlf][crlf][split]CONNECT [host_port] HTTP/1.1[crlf]Host: $h[crlf]Connection: Keep-Alive[crlf][crlf]",
                        recommendedTls = false,
                        recommendedPort = 80
                    )
                )
            }

            else -> {
                list.add(
                    GeneratedPayload(
                        title = "1. WebSocket Directo (Host: $h)",
                        subtitle = "Estructura estándar WebSocket limpia",
                        payload = "GET / HTTP/1.1[crlf]Host: $h[crlf]Upgrade: websocket[crlf]Connection: Upgrade[crlf][crlf]",
                        recommendedTls = has443 && !has80,
                        recommendedPort = res.recommendedPort()
                    )
                )
                list.add(
                    GeneratedPayload(
                        title = "2. Directo + Split + WebSocket",
                        subtitle = "Cabecera doble con división instantánea para evadir filtros",
                        payload = "GET / HTTP/1.1[crlf]Host: $h[crlf][crlf][split]GET / HTTP/1.1[crlf]Host: [host][crlf]Upgrade: websocket[crlf]Connection: Upgrade[crlf][crlf]",
                        recommendedTls = false,
                        recommendedPort = 80
                    )
                )
                list.add(
                    GeneratedPayload(
                        title = "3. SSL/TLS + SNI ('$h')",
                        subtitle = "Recomendado si el host responde por HTTPS (puerto 443)",
                        payload = "GET wss://[host]/ HTTP/1.1[crlf]Host: $h[crlf]Upgrade: websocket[crlf]Connection: Upgrade[crlf][crlf]",
                        recommendedTls = true,
                        recommendedPort = 443
                    )
                )
                list.add(
                    GeneratedPayload(
                        title = "4. Proxy CONNECT Clásico",
                        subtitle = "Para usar junto a Proxy HTTP puerto 80 / 8080",
                        payload = "CONNECT [host_port] HTTP/1.1[crlf]Host: $h[crlf]Proxy-Connection: Keep-Alive[crlf][crlf]",
                        recommendedTls = false,
                        recommendedPort = if (8080 in res.openPorts) 8080 else 80
                    )
                )
            }
        }
        return list
    }

    fun formatCopyExport(
        allResults: List<HostCheckResult>,
        visibleResults: List<HostCheckResult>,
        mode: CopyExportMode
    ): Pair<String, Int> {
        val selected: List<HostCheckResult> = when (mode) {
            CopyExportMode.ALL_SCANNED -> allResults
            CopyExportMode.CDN_ONLY -> allResults.filter { it.isCdnMatch }
            CopyExportMode.CLOUDFLARE_ONLY -> allResults.filter { it.cdnProvider == CdnProvider.CLOUDFLARE }
            CopyExportMode.CLOUDFRONT_ONLY -> allResults.filter { it.cdnProvider == CdnProvider.CLOUDFRONT }
            CopyExportMode.ACTIVE_ONLY -> allResults.filter { it.isReachable }
            CopyExportMode.CURRENT_FILTER -> visibleResults
            CopyExportMode.ROTATE_FORMAT -> visibleResults.ifEmpty { allResults }
            CopyExportMode.FULL_REPORT -> visibleResults.ifEmpty { allResults }
        }

        if (selected.isEmpty()) return "" to 0

        val text = when (mode) {
            CopyExportMode.ROTATE_FORMAT -> {
                val hosts = selected.map { it.host }.distinct()
                "[rotate=${hosts.joinToString(";")}]"
            }
            CopyExportMode.FULL_REPORT -> {
                selected.joinToString("\n\n") { res ->
                    buildString {
                        append("Host: ${res.host}\n")
                        append("CDN: ${res.cdnProvider.displayName} (${res.cdnReason})\n")
                        append("País/Nodo: ${res.countryInfo}\n")
                        append("Compañía/Red: ${res.companyInfo}\n")
                        append("Puertos: ${res.portsSummaryText()}\n")
                        append("Estado: ${res.bestStatusText()}")
                        if (res.latencyMs > 0L) append(" (${res.latencyMs} ms)")
                        if (res.primaryIp.isNotBlank()) append("\nIP: ${res.primaryIp}")
                    }
                }
            }
            else -> selected.map { it.host }.distinct().joinToString("\n")
        }
        return text to selected.size
    }

    private suspend fun probeOpenPorts(ipOrHost: String, ports: List<Int>): List<Int> = coroutineScope {
        val sem = Semaphore(8)
        ports.map { port ->
            async {
                sem.withPermit {
                    val sock = Socket(Proxy.NO_PROXY)
                    try {
                        sock.tcpNoDelay = true
                        sock.connect(InetSocketAddress(ipOrHost, port), 1_600)
                        port
                    } catch (_: Exception) {
                        null
                    } finally {
                        try {
                            sock.close()
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }.awaitAll().filterNotNull()
    }

    private fun lookupGeoIpCached(ip: String): GeoIpEntry? {
        geoIpCache[ip]?.let { return it }
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://ip-api.com/json/$ip?fields=status,country,countryCode,isp,org").openConnection() as HttpURLConnection).apply {
                connectTimeout = 1_600
                readTimeout = 1_800
                setRequestProperty("User-Agent", UA)
            }
            if (conn.responseCode !in 200..299) return null
            val raw = conn.inputStream.bufferedReader().use { it.readText() }
            val obj = JSONObject(raw)
            if (obj.optString("status") != "success") return null
            GeoIpEntry(
                country = obj.optString("country", "").trim(),
                countryCode = obj.optString("countryCode", "").trim().uppercase(Locale.US),
                isp = obj.optString("isp", "").trim(),
                org = obj.optString("org", "").trim()
            ).also {
                if (geoIpCache.size > 150) geoIpCache.clear()
                geoIpCache[ip] = it
            }
        } catch (_: Exception) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun extractEdgePopCode(headers: Map<String, List<String>>, reverseDns: String): String {
        headers["cf-ray"]?.firstOrNull()?.let { ray ->
            val pop = ray.substringAfterLast('-', "").trim().uppercase(Locale.US)
            if (pop.length == 3 && pop.all { it in 'A'..'Z' }) return pop
        }
        headers["x-amz-cf-pop"]?.firstOrNull()?.let { popHdr ->
            val pop = popHdr.take(3).uppercase(Locale.US)
            if (pop.length == 3 && pop.all { it in 'A'..'Z' }) return pop
        }
        Regex("\\.([a-z]{3})\\d+\\.r\\.cloudfront\\.net", RegexOption.IGNORE_CASE)
            .find(reverseDns)
            ?.groupValues
            ?.getOrNull(1)
            ?.uppercase(Locale.US)
            ?.let { return it }
        return ""
    }

    private fun inferCountryFromTld(host: String): String? {
        if (isIpLiteral(host)) return null
        val tld = host.substringAfterLast('.').lowercase(Locale.US)
        return TLD_COUNTRY_MAP[tld]
    }

    private fun countryFlagEmoji(countryCode: String): String {
        if (countryCode.length != 2) return "🌐"
        val c1 = Character.codePointAt(countryCode, 0) - 'A'.code + 0x1F1E6
        val c2 = Character.codePointAt(countryCode, 1) - 'A'.code + 0x1F1E6
        return String(Character.toChars(c1)) + String(Character.toChars(c2))
    }

    private fun buildCountrySummary(host: String, popCode: String, geo: GeoIpEntry?): String {
        val parts = mutableListOf<String>()
        inferCountryFromTld(host)?.let { parts.add("Dominio: $it") }
        if (popCode.isNotEmpty()) {
            val mappedPop = POP_COUNTRY_MAP[popCode] ?: "Nodo $popCode"
            parts.add("Edge: $mappedPop")
        }
        if (geo != null && geo.country.isNotEmpty()) {
            val flag = countryFlagEmoji(geo.countryCode)
            val geoStr = "$flag ${geo.country}"
            if (parts.none { it.contains(geo.country, ignoreCase = true) }) {
                parts.add("IP: $geoStr")
            }
        }
        return if (parts.isEmpty()) "🌐 Global / Anycast (multipaís)" else parts.joinToString(" • ")
    }

    private fun inferBrandOrCarrier(
        host: String,
        reverseDns: String,
        geo: GeoIpEntry?,
        provider: CdnProvider
    ): String {
        val text = "$host $reverseDns ${geo?.isp.orEmpty()} ${geo?.org.orEmpty()}".lowercase(Locale.US)
        val carrierOrSite = when {
            text.contains("personal.com") || text.contains("telecom.com.ar") || text.contains("fibertel") || text.contains("flow.com") ->
                "Personal / Telecom (Argentina)"
            text.contains("claro") -> "Claro / América Móvil"
            text.contains("movistar") || text.contains("telefonica") -> "Movistar / Telefónica"
            text.contains("tuenti") -> "Tuenti"
            text.contains("telcel") -> "Telcel (México)"
            text.contains("entel") -> "Entel"
            text.contains("tigo") -> "Tigo"
            text.contains("wom") -> "WOM"
            text.contains("bitel") -> "Bitel (Perú)"
            text.contains("vivo.com.br") -> "Vivo (Brasil)"
            text.contains("tim.com.br") || text.contains("timbrasil") -> "TIM (Brasil)"
            text.contains("antel") -> "Antel (Uruguay)"
            text.contains("digitel") -> "Digitel (Venezuela)"
            text.contains("operamini") || text.contains("opera.com") -> "Opera / Opera Mini"
            text.contains("whatsapp") || text.contains("fbcdn") || text.contains("facebook") || text.contains("instagram") ->
                "Meta (WhatsApp / FB / IG)"
            text.contains("tiktok") || text.contains("byteoversea") || text.contains("bytedance") ->
                "TikTok / ByteDance"
            text.contains("mercadolibre") || text.contains("mercadopago") -> "Mercado Libre / Pago"
            text.contains("netflix") || text.contains("nflx") -> "Netflix"
            text.contains("spotify") -> "Spotify"
            text.contains("youtube") || text.contains("googlevideo") -> "YouTube / Google"
            else -> ""
        }

        val networkOrg = geo?.isp?.ifBlank { geo.org }.orEmpty()
        return buildList {
            if (carrierOrSite.isNotEmpty()) add("Empresa/App: $carrierOrSite")
            if (provider != CdnProvider.DIRECT && provider != CdnProvider.UNRESOLVED) {
                add("CDN: ${provider.displayName}")
            }
            if (networkOrg.isNotEmpty() && !networkOrg.equals(provider.displayName, ignoreCase = true)) {
                add("Red IP: $networkOrg")
            }
        }.joinToString(" • ").ifBlank { "Servidor / Red directa" }
    }

    private fun standardPortsForProvider(provider: CdnProvider): String {
        return when (provider) {
            CdnProvider.CLOUDFLARE -> "80, 443, 8080, 8443, 2052, 2082, 2083, 2086, 2087, 2095, 2096"
            CdnProvider.CLOUDFRONT -> "80, 443"
            CdnProvider.FASTLY, CdnProvider.AKAMAI, CdnProvider.GOOGLE, CdnProvider.AZURE, CdnProvider.BUNNY -> "80, 443"
            CdnProvider.DIRECT, CdnProvider.UNRESOLVED -> "80, 443, 8080, 8443"
        }
    }

    private fun buildCompatibilityAdvice(
        host: String,
        provider: CdnProvider,
        openPorts: List<Int>,
        httpCode: Int,
        httpsCode: Int
    ): String {
        val portsTxt = if (openPorts.isNotEmpty()) openPorts.joinToString("/") else "sin puertos web"
        return when (provider) {
            CdnProvider.CLOUDFLARE ->
                "Apto como Host/SNI Cloudflare (puertos $portsTxt). Funciona en operadoras compatibles con método Cloudflare (WS 80 / TLS 443)."
            CdnProvider.CLOUDFRONT ->
                "Apto como Host/Proxy CloudFront (puertos $portsTxt). Ideal para métodos CloudFront (WS/Split 80 o TLS 443) en operadoras que lo admitan."
            CdnProvider.FASTLY, CdnProvider.AKAMAI, CdnProvider.GOOGLE, CdnProvider.AZURE, CdnProvider.BUNNY ->
                "CDN ${provider.displayName} activa ($portsTxt). Prueba como SNI en puerto 443 o Split HTTP."
            CdnProvider.DIRECT ->
                if (httpCode > 0 || httpsCode > 0) {
                    "Servidor directo sin CDN ($portsTxt). Útil como SNI directo si el dominio '$host' tiene acceso libre en tu chip."
                } else {
                    "Host sin CDN web visible; verifica conectividad con proxy o en modo datos."
                }
            CdnProvider.UNRESOLVED ->
                "No resolvió DNS en esta red."
        }
    }

    private fun probeHttpDirect(hostHeader: String, connectHost: String, port: Int): ProbeOutcome {
        val sock = Socket(Proxy.NO_PROXY)
        return try {
            sock.tcpNoDelay = true
            sock.soTimeout = 3_000
            val t0 = System.nanoTime()
            sock.connect(InetSocketAddress(connectHost, port), 2_800)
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
            raw.connect(InetSocketAddress(connectHost, port), 3_000)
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
            sslSock.soTimeout = 3_200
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
