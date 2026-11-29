package com.hcyoni.vpn.model

import org.json.JSONArray
import org.json.JSONObject

data class PanelUpdateInfo(
    val versionCode: Int = 0,
    val versionName: String = "",
    val changelog: String = "",
    val downloadUrl: String = "",
    val mandatory: Boolean = false
)

data class PanelNotice(
    val id: String,
    val title: String,
    val message: String,
    val linkUrl: String = "",
    val createdAt: String = ""
)

data class PanelTheme(
    val id: String,
    val name: String,
    val bgStart: String = "#050811",
    val bgEnd: String = "#0D172E",
    val cardColor: String = "#101C36",
    val accentPrimary: String = "#00F0FF",
    val accentSecondary: String = "#00FFA3",
    val effect: String = "none", // "none", "stars", "snow", "grid"
    val backgroundImageUrl: String = "",
    val isBuiltIn: Boolean = false
)

data class PanelServerItem(
    val id: String,
    val name: String,
    val description: String = "",
    val icon: String = "🚀",
    val sshHost: String = "",
    val sshPort: Int = 22,
    val proxyHost: String = "",
    val proxyPort: Int = 80,
    val useTls: Boolean = false,
    val sniHost: String = "",
    val payload: String = VpnConfig.DEFAULT_PAYLOAD,
    val banner: String = "",
    val creatorTag: String = "",
    val forceHwidAuth: Boolean = false,
    val lockPayload: Boolean = true,
    val lockServerAndProxy: Boolean = true,
    val lockCredentials: Boolean = false,
    val allowWifiShare: Boolean = true,
    val mobileDataOnly: Boolean = false,
    val blockRoot: Boolean = false,
    val udpgwPort: Int = 7300,
    val expiryDateMillis: Long = 0L
) {
    fun toVpnConfig(current: VpnConfig): VpnConfig {
        val lockCreds = forceHwidAuth || lockCredentials
        return current.copy(
            profileName = name.ifBlank { "Servidor HC YONI" },
            sshHost = sshHost,
            sshPort = sshPort,
            proxyHost = proxyHost,
            proxyPort = proxyPort,
            useTls = useTls,
            sniHost = sniHost,
            payload = payload,
            configNote = banner,
            creatorTag = creatorTag.ifBlank { current.creatorTag },
            forceHwidAuth = forceHwidAuth,
            useHwidWhenEmpty = if (forceHwidAuth) true else current.useHwidWhenEmpty,
            username = if (forceHwidAuth) "" else current.username,
            password = if (forceHwidAuth) "" else current.password,
            privateKey = if (forceHwidAuth) "" else current.privateKey,
            lockPayload = lockPayload,
            lockServerAndProxy = lockServerAndProxy,
            lockCredentials = lockCreds,
            allowWifiShare = allowWifiShare,
            wifiShareEnabled = if (allowWifiShare) current.wifiShareEnabled else false,
            mobileDataOnly = mobileDataOnly,
            blockRoot = blockRoot,
            udpgwPort = udpgwPort,
            expiryDateMillis = expiryDateMillis
        )
    }
}

data class PanelSyncResponse(
    val storeUrl: String = "",
    val appUpdate: PanelUpdateInfo? = null,
    val notices: List<PanelNotice> = emptyList(),
    val themes: List<PanelTheme> = emptyList(),
    val servers: List<PanelServerItem> = emptyList()
) {
    companion object {
        fun fromJson(raw: String): PanelSyncResponse {
            val root = JSONObject(raw)
            val storeUrl = root.optString("storeUrl", "").trim()

            val updObj = root.optJSONObject("appUpdate")
            val update = if (updObj != null && updObj.optInt("versionCode", 0) > 0) {
                PanelUpdateInfo(
                    versionCode = updObj.optInt("versionCode", 0),
                    versionName = updObj.optString("versionName", ""),
                    changelog = updObj.optString("changelog", ""),
                    downloadUrl = updObj.optString("downloadUrl", "").trim(),
                    mandatory = updObj.optBoolean("mandatory", false)
                )
            } else {
                null
            }

            val noticesList = parseNotices(root.optJSONArray("notices"))
            val themesList = parseThemes(root.optJSONArray("themes"))
            val serversList = parseServers(root.optJSONArray("servers"))

            return PanelSyncResponse(
                storeUrl = storeUrl,
                appUpdate = update,
                notices = noticesList,
                themes = themesList,
                servers = serversList
            )
        }

        private fun parseNotices(arr: JSONArray?): List<PanelNotice> {
            if (arr == null) return emptyList()
            val out = mutableListOf<PanelNotice>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "").ifBlank { "notice_$i" }
                val title = o.optString("title", "Aviso").trim()
                val msg = o.optString("message", "").trim()
                if (msg.isNotEmpty()) {
                    out.add(
                        PanelNotice(
                            id = id,
                            title = title,
                            message = msg,
                            linkUrl = o.optString("linkUrl", "").trim(),
                            createdAt = o.optString("createdAt", "").trim()
                        )
                    )
                }
            }
            return out
        }

        private fun parseThemes(arr: JSONArray?): List<PanelTheme> {
            if (arr == null) return emptyList()
            val out = mutableListOf<PanelTheme>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "").trim()
                val name = o.optString("name", "").trim()
                if (id.isNotEmpty() && name.isNotEmpty()) {
                    out.add(
                        PanelTheme(
                            id = id,
                            name = name,
                            bgStart = o.optString("bgStart", "#050811"),
                            bgEnd = o.optString("bgEnd", "#0D172E"),
                            cardColor = o.optString("cardColor", "#101C36"),
                            accentPrimary = o.optString("accentPrimary", "#00F0FF"),
                            accentSecondary = o.optString("accentSecondary", "#00FFA3"),
                            effect = o.optString("effect", "none").lowercase(),
                            backgroundImageUrl = o.optString("backgroundImageUrl", "").trim(),
                            isBuiltIn = false
                        )
                    )
                }
            }
            return out
        }

        private fun parseServers(arr: JSONArray?): List<PanelServerItem> {
            if (arr == null) return emptyList()
            val out = mutableListOf<PanelServerItem>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val sshHost = o.optString("sshHost", "").trim()
                val name = o.optString("name", "").trim()
                if (sshHost.isEmpty() || name.isEmpty()) continue
                out.add(
                    PanelServerItem(
                        id = o.optString("id", "srv_$i"),
                        name = name,
                        description = o.optString("description", "").trim(),
                        icon = o.optString("icon", "🚀").ifBlank { "🚀" },
                        sshHost = sshHost,
                        sshPort = o.optInt("sshPort", 22).coerceIn(1, 65535),
                        proxyHost = o.optString("proxyHost", "").trim(),
                        proxyPort = o.optInt("proxyPort", 80).coerceIn(1, 65535),
                        useTls = o.optBoolean("useTls", false),
                        sniHost = o.optString("sniHost", "").trim(),
                        payload = o.optString("payload", VpnConfig.DEFAULT_PAYLOAD),
                        banner = o.optString("banner", ""),
                        creatorTag = o.optString("creatorTag", "").trim(),
                        forceHwidAuth = o.optBoolean("forceHwidAuth", false),
                        lockPayload = o.optBoolean("lockPayload", true),
                        lockServerAndProxy = o.optBoolean("lockServerAndProxy", true),
                        lockCredentials = o.optBoolean("lockCredentials", false),
                        allowWifiShare = o.optBoolean("allowWifiShare", true),
                        mobileDataOnly = o.optBoolean("mobileDataOnly", false),
                        blockRoot = o.optBoolean("blockRoot", false),
                        udpgwPort = o.optInt("udpgwPort", 7300).coerceIn(1, 65535),
                        expiryDateMillis = o.optLong("expiryDateMillis", 0L)
                    )
                )
            }
            return out
        }
    }
}
