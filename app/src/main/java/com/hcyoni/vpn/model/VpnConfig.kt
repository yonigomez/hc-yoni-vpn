package com.hcyoni.vpn.model

import org.json.JSONArray
import org.json.JSONObject

enum class VpnState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    CONNECTED_NO_TRAFFIC,
    RECONNECTING,
    AUTH_ERROR,
    SERVER_ERROR,
    ERROR;

    fun isActiveTunnel(): Boolean {
        return this == CONNECTING ||
            this == CONNECTED ||
            this == CONNECTED_NO_TRAFFIC ||
            this == RECONNECTING
    }

    fun isErrorState(): Boolean {
        return this == ERROR || this == AUTH_ERROR || this == SERVER_ERROR
    }
}

enum class LogLevel {
    INFO,
    SUCCESS,
    WARN,
    ERROR
}

data class LogEntry(
    val timestamp: String,
    val tag: String,
    val message: String,
    val level: LogLevel = LogLevel.INFO,
    val isHtmlBanner: Boolean = false
)

data class TrafficStats(
    val txBytes: Long = 0L,
    val rxBytes: Long = 0L,
    val txRateBps: Long = 0L,
    val rxRateBps: Long = 0L,
    val connectedSinceMs: Long = 0L
)

data class ServerMethodConfig(
    val label: String = "",
    val sshHost: String = "",
    val sshPort: Int = 22,
    val proxyHost: String = "",
    val proxyPort: Int = 80,
    val useTls: Boolean = false,
    val sniHost: String = "",
    val payload: String = VpnConfig.DEFAULT_PAYLOAD,
    val udpgwPort: Int = 7300
) {
    fun toJson(): JSONObject {
        return JSONObject().apply {
            put("label", label)
            put("sshHost", sshHost)
            put("sshPort", sshPort)
            put("proxyHost", proxyHost)
            put("proxyPort", proxyPort)
            put("useTls", useTls)
            put("sniHost", sniHost)
            put("payload", payload)
            put("udpgwPort", udpgwPort)
        }
    }

    companion object {
        fun fromJson(
            obj: JSONObject,
            defaultSshHost: String = "",
            defaultUdpgwPort: Int = 7300
        ): ServerMethodConfig? {
            val host = obj.optString("sshHost", "").trim().ifBlank { defaultSshHost.trim() }
            if (host.isEmpty()) return null
            return ServerMethodConfig(
                label = obj.optString("label", "").trim(),
                sshHost = host,
                sshPort = obj.optInt("sshPort", 22).coerceIn(1, 65535),
                proxyHost = obj.optString("proxyHost", "").trim(),
                proxyPort = obj.optInt("proxyPort", 80).coerceIn(1, 65535),
                useTls = obj.optBoolean("useTls", false),
                sniHost = obj.optString("sniHost", "").trim(),
                payload = obj.optString("payload", VpnConfig.DEFAULT_PAYLOAD),
                udpgwPort = obj.optInt("udpgwPort", defaultUdpgwPort).coerceIn(1, 65535)
            )
        }
    }
}

data class VpnConfig(
    val profileName: String = "Servidor HC YONI",
    val usePanelMode: Boolean = false,
    val selectedPanelServerId: String = "",
    val sshHost: String = "",
    val sshPort: Int = 22,
    val username: String = "",
    val password: String = "",
    val privateKey: String = "",
    val proxyHost: String = "",
    val proxyPort: Int = 80,
    val payload: String = DEFAULT_PAYLOAD,
    val sniHost: String = "",
    val useTls: Boolean = false,
    val fallbackMethods: List<ServerMethodConfig> = emptyList(),
    val dnsServer: String = "8.8.8.8",
    val secondaryDns: String = "1.1.1.1",
    val useCustomDns: Boolean = false,
    val enableIpv6: Boolean = false,
    val autoReconnect: Boolean = true,
    val autoStartOnBoot: Boolean = false,
    val keepAliveIntervalSec: Int = 25,
    val udpgwEnabled: Boolean = true,
    val udpgwPort: Int = 7300,
    val useHwidWhenEmpty: Boolean = true,
    val forceHwidAuth: Boolean = false,
    val wifiShareEnabled: Boolean = false,
    val wifiSharePort: Int = 8080,
    val allowWifiShare: Boolean = true,
    val gamingModeOnly: Boolean = false,
    val gamingAllowedApps: Set<String> = emptySet(),
    val excludedApps: Set<String> = emptySet(),
    val lockPayload: Boolean = false,
    val lockServerAndProxy: Boolean = false,
    val unlockProxy: Boolean = false,
    val lockCredentials: Boolean = false,
    val mobileDataOnly: Boolean = false,
    val blockRoot: Boolean = false,
    val lockedHwid: String = "",
    val expiryDateMillis: Long = 0L,
    val configNote: String = "",
    val creatorTag: String = "",
    val hideServerBanner: Boolean = false
) {
    fun hasAnyLock(): Boolean {
        return lockPayload || lockServerAndProxy || lockCredentials ||
            mobileDataOnly || blockRoot || lockedHwid.isNotBlank() ||
            expiryDateMillis > 0L || !allowWifiShare || forceHwidAuth
    }

    fun allMethods(): List<ServerMethodConfig> {
        val out = mutableListOf<ServerMethodConfig>()
        if (sshHost.isNotBlank()) {
            out.add(
                ServerMethodConfig(
                    label = "Método 1",
                    sshHost = sshHost,
                    sshPort = sshPort,
                    proxyHost = proxyHost,
                    proxyPort = proxyPort,
                    useTls = useTls,
                    sniHost = sniHost,
                    payload = payload,
                    udpgwPort = udpgwPort
                )
            )
        }
        fallbackMethods.forEachIndexed { idx, m ->
            if (m.sshHost.isNotBlank()) {
                out.add(m.copy(label = m.label.ifBlank { "Método ${idx + 2}" }))
            }
        }
        return out
    }

    fun applyMethod(method: ServerMethodConfig): VpnConfig {
        return copy(
            sshHost = method.sshHost,
            sshPort = method.sshPort,
            proxyHost = method.proxyHost,
            proxyPort = method.proxyPort,
            useTls = method.useTls,
            sniHost = method.sniHost,
            payload = method.payload,
            udpgwPort = method.udpgwPort
        )
    }

    fun toJson(includeSecrets: Boolean = true): String {
        val obj = JSONObject()
        obj.put("profileName", profileName)
        obj.put("usePanelMode", usePanelMode)
        obj.put("selectedPanelServerId", selectedPanelServerId)
        obj.put("sshHost", sshHost)
        obj.put("sshPort", sshPort)
        obj.put("username", if (includeSecrets && !forceHwidAuth) username else "")
        obj.put("password", if (includeSecrets && !forceHwidAuth) password else "")
        obj.put("privateKey", if (includeSecrets && !forceHwidAuth) privateKey else "")
        obj.put("proxyHost", proxyHost)
        obj.put("proxyPort", proxyPort)
        obj.put("payload", payload)
        obj.put("sniHost", sniHost)
        obj.put("useTls", useTls)

        val fmArr = JSONArray()
        fallbackMethods.forEach { fmArr.put(it.toJson()) }
        obj.put("fallbackMethods", fmArr)

        obj.put("dnsServer", dnsServer)
        obj.put("secondaryDns", secondaryDns)
        obj.put("useCustomDns", useCustomDns)
        obj.put("enableIpv6", enableIpv6)
        obj.put("autoReconnect", autoReconnect)
        obj.put("autoStartOnBoot", autoStartOnBoot)
        obj.put("keepAliveIntervalSec", keepAliveIntervalSec)
        obj.put("udpgwEnabled", udpgwEnabled)
        obj.put("udpgwPort", udpgwPort)
        obj.put("useHwidWhenEmpty", useHwidWhenEmpty)
        obj.put("forceHwidAuth", forceHwidAuth)
        obj.put("wifiShareEnabled", wifiShareEnabled)
        obj.put("wifiSharePort", wifiSharePort)
        obj.put("allowWifiShare", allowWifiShare)
        obj.put("gamingModeOnly", gamingModeOnly)
        obj.put("lockPayload", lockPayload)
        obj.put("lockServerAndProxy", lockServerAndProxy)
        obj.put("unlockProxy", unlockProxy)
        obj.put("lockCredentials", lockCredentials)
        obj.put("mobileDataOnly", mobileDataOnly)
        obj.put("blockRoot", blockRoot)
        obj.put("lockedHwid", lockedHwid)
        obj.put("expiryDateMillis", expiryDateMillis)
        obj.put("configNote", configNote)
        obj.put("creatorTag", creatorTag)
        obj.put("hideServerBanner", hideServerBanner)

        val exArr = JSONArray()
        excludedApps.sorted().forEach { exArr.put(it) }
        obj.put("excludedApps", exArr)

        val gmArr = JSONArray()
        gamingAllowedApps.sorted().forEach { gmArr.put(it) }
        obj.put("gamingAllowedApps", gmArr)
        return obj.toString(2)
    }

    companion object {
        const val DEFAULT_PAYLOAD =
            "GET / HTTP/1.1[crlf]Host: [host][crlf]Upgrade: websocket[crlf]Connection: Upgrade[crlf][crlf]"

        fun fromJson(raw: String): VpnConfig {
            val obj = JSONObject(raw)
            val sshHost = obj.optString("sshHost", "").trim()
            val udpgwPort = obj.optInt("udpgwPort", 7300).coerceIn(1, 65535)

            val fallbacks = mutableListOf<ServerMethodConfig>()
            obj.optJSONArray("fallbackMethods")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val mObj = arr.optJSONObject(i) ?: continue
                    ServerMethodConfig.fromJson(mObj, sshHost, udpgwPort)?.let { fallbacks.add(it) }
                }
            }

            val excluded = mutableSetOf<String>()
            obj.optJSONArray("excludedApps")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val pkg = arr.optString(i, "").trim()
                    if (pkg.isNotEmpty()) excluded.add(pkg)
                }
            }
            val gaming = mutableSetOf<String>()
            obj.optJSONArray("gamingAllowedApps")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val pkg = arr.optString(i, "").trim()
                    if (pkg.isNotEmpty()) gaming.add(pkg)
                }
            }
            return VpnConfig(
                profileName = obj.optString("profileName", "Servidor HC YONI"),
                usePanelMode = obj.optBoolean("usePanelMode", false),
                selectedPanelServerId = obj.optString("selectedPanelServerId", ""),
                sshHost = sshHost,
                sshPort = obj.optInt("sshPort", 22).coerceIn(1, 65535),
                username = obj.optString("username", "").trim(),
                password = obj.optString("password", ""),
                privateKey = obj.optString("privateKey", ""),
                proxyHost = obj.optString("proxyHost", "").trim(),
                proxyPort = obj.optInt("proxyPort", 80).coerceIn(1, 65535),
                payload = obj.optString("payload", DEFAULT_PAYLOAD),
                sniHost = obj.optString("sniHost", "").trim(),
                useTls = obj.optBoolean("useTls", false),
                fallbackMethods = fallbacks,
                dnsServer = obj.optString("dnsServer", "8.8.8.8").ifBlank { "8.8.8.8" },
                secondaryDns = obj.optString("secondaryDns", "1.1.1.1").ifBlank { "1.1.1.1" },
                useCustomDns = obj.optBoolean("useCustomDns", false),
                enableIpv6 = obj.optBoolean("enableIpv6", false),
                autoReconnect = obj.optBoolean("autoReconnect", true),
                autoStartOnBoot = obj.optBoolean("autoStartOnBoot", false),
                keepAliveIntervalSec = obj.optInt("keepAliveIntervalSec", 25).coerceIn(5, 120),
                udpgwEnabled = obj.optBoolean("udpgwEnabled", true),
                udpgwPort = udpgwPort,
                useHwidWhenEmpty = obj.optBoolean("useHwidWhenEmpty", true),
                forceHwidAuth = obj.optBoolean("forceHwidAuth", false),
                wifiShareEnabled = obj.optBoolean("wifiShareEnabled", false),
                wifiSharePort = obj.optInt("wifiSharePort", 8080).coerceIn(1024, 65535),
                allowWifiShare = obj.optBoolean("allowWifiShare", true),
                gamingModeOnly = obj.optBoolean("gamingModeOnly", false),
                gamingAllowedApps = gaming,
                excludedApps = excluded,
                lockPayload = obj.optBoolean("lockPayload", false),
                lockServerAndProxy = obj.optBoolean("lockServerAndProxy", false),
                unlockProxy = obj.optBoolean("unlockProxy", false),
                lockCredentials = obj.optBoolean("lockCredentials", false),
                mobileDataOnly = obj.optBoolean("mobileDataOnly", false),
                blockRoot = obj.optBoolean("blockRoot", false),
                lockedHwid = obj.optString("lockedHwid", "").trim(),
                expiryDateMillis = obj.optLong("expiryDateMillis", 0L),
                configNote = obj.optString("configNote", ""),
                creatorTag = obj.optString("creatorTag", "").trim(),
                hideServerBanner = obj.optBoolean("hideServerBanner", false)
            )
        }
    }
}
