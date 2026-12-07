package com.hcyoni.vpn.data

import android.content.Context
import com.hcyoni.vpn.model.PanelServerItem
import com.hcyoni.vpn.model.PanelSyncResponse
import com.hcyoni.vpn.model.PanelTheme
import com.hcyoni.vpn.model.VpnConfig
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

object PanelRepository {

    private const val PANEL_USE_HTTPS = false
    private const val PANEL_HOST = "142.249.120.240"
    private const val PANEL_PORT = 8090

    const val DEFAULT_INSTALL_THEME_ID = "christmas_4k"
    const val DEFAULT_PANEL_URL = ""

    private const val CACHE_FILE = "panel_sync_cache.json"
    private const val PREFS_META = "hc_yoni_prefs"
    private const val KEY_LAST_PANEL_DEFAULT_THEME = "last_panel_default_theme_id"
    private val cacheLock = Any()

    @Volatile
    private var lastRawJson: String? = null
    @Volatile
    private var lastParsedResponse: PanelSyncResponse? = null

    data class LiveSyncResult(
        val response: PanelSyncResponse,
        val changed: Boolean
    )

    sealed class CodeRedeemResult {
        data class Success(
            val server: PanelServerItem,
            val customConfig: VpnConfig?,
            val isPublicPanelServer: Boolean,
            val latestPanel: PanelSyncResponse? = null
        ) : CodeRedeemResult()

        data class Failure(val message: String) : CodeRedeemResult()
    }

    val BUILTIN_THEMES: List<PanelTheme> = listOf(
        PanelTheme(
            id = "christmas_4k",
            name = "Navidad & Papá Noel 4K",
            bgStart = "#061911",
            bgEnd = "#2A0812",
            cardColor = "#10261D",
            accentPrimary = "#00FFA3",
            accentSecondary = "#FFD700",
            effect = "christmas_santa",
            isBuiltIn = true
        ),
        PanelTheme(
            id = "cyber_neon",
            name = "Cyber Neón 4K",
            bgStart = "#050811",
            bgEnd = "#0D1833",
            cardColor = "#101C36",
            accentPrimary = "#00F0FF",
            accentSecondary = "#00FFA3",
            effect = "grid",
            isBuiltIn = true
        ),
        PanelTheme(
            id = "neural_4k",
            name = "Red Neuronal 4K",
            bgStart = "#040814",
            bgEnd = "#0B1E3B",
            cardColor = "#0D1B34",
            accentPrimary = "#00F0FF",
            accentSecondary = "#38BDF8",
            effect = "neurons",
            isBuiltIn = true
        ),
        PanelTheme(
            id = "galaxy_4k",
            name = "Galaxia Cósmica 4K",
            bgStart = "#040212",
            bgEnd = "#1E0B4B",
            cardColor = "#140B33",
            accentPrimary = "#C084FC",
            accentSecondary = "#38BDF8",
            effect = "galaxy",
            isBuiltIn = true
        ),
        PanelTheme(
            id = "matrix_4k",
            name = "Matrix Digital 4K",
            bgStart = "#020704",
            bgEnd = "#072210",
            cardColor = "#0A1B10",
            accentPrimary = "#00FF66",
            accentSecondary = "#00E5FF",
            effect = "matrix",
            isBuiltIn = true
        ),
        PanelTheme(
            id = "crimson_gamer",
            name = "Gamer Fuego 4K",
            bgStart = "#0E0409",
            bgEnd = "#2D0814",
            cardColor = "#1F0A12",
            accentPrimary = "#FF3366",
            accentSecondary = "#FFB800",
            effect = "fire",
            isBuiltIn = true
        )
    )

    private fun buildPanelBaseUrl(): String {
        val scheme = if (PANEL_USE_HTTPS) "https" else "http"
        val defaultPort = if (PANEL_USE_HTTPS) 443 else 80
        val portSuffix = if (PANEL_PORT == defaultPort) "" else ":$PANEL_PORT"
        return "$scheme://$PANEL_HOST$portSuffix"
    }

    fun getAllThemes(panelResponse: PanelSyncResponse): List<PanelTheme> {
        val merged = LinkedHashMap<String, PanelTheme>()
        BUILTIN_THEMES.forEach { merged[it.id] = it }
        panelResponse.themes.forEach { merged[it.id] = it }
        return merged.values.toList()
    }

    fun resolveTheme(panelResponse: PanelSyncResponse, themeId: String): PanelTheme {
        val all = getAllThemes(panelResponse)
        return all.firstOrNull { it.id == themeId }
            ?: all.firstOrNull { it.id == DEFAULT_INSTALL_THEME_ID }
            ?: BUILTIN_THEMES.first()
    }

    fun applyPanelDefaultThemeIfNew(context: Context, panel: PanelSyncResponse) {
        val desired = panel.defaultThemeId.trim()
        if (desired.isEmpty()) return
        if (getAllThemes(panel).none { it.id == desired }) return

        val userPicked = ConfigStore.isUserPickedTheme(context)
        val prefs = context.applicationContext.getSharedPreferences(PREFS_META, Context.MODE_PRIVATE)
        val lastApplied = prefs.getString(KEY_LAST_PANEL_DEFAULT_THEME, "").orEmpty()

        if (!userPicked || (desired != lastApplied && lastApplied.isNotEmpty())) {
            if (desired != lastApplied) {
                prefs.edit().putString(KEY_LAST_PANEL_DEFAULT_THEME, desired).apply()
                ConfigStore.saveActiveThemeId(context, desired, fromUser = false)
            } else if (!userPicked) {
                ConfigStore.saveActiveThemeId(context, desired, fromUser = false)
            }
        }
    }

    fun syncFromPanelLive(context: Context): LiveSyncResult? {
        val endpoint = "${buildPanelBaseUrl()}/api/public/app-sync"
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2_500
                readTimeout = 3_200
                useCaches = false
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("Connection", "keep-alive")
                setRequestProperty("User-Agent", "HC-YONI-Android")
            }
            if (conn.responseCode in 200..299) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val prevRaw = lastRawJson ?: readRawCacheFromDisk(context)
                if (prevRaw != null && body == prevRaw) {
                    val existing = lastParsedResponse ?: PanelSyncResponse.fromJson(body).also {
                        lastParsedResponse = it
                        lastRawJson = body
                    }
                    LiveSyncResult(response = existing, changed = false)
                } else {
                    val parsed = PanelSyncResponse.fromJson(body)
                    lastRawJson = body
                    lastParsedResponse = parsed
                    saveCache(context, body)
                    LiveSyncResult(response = parsed, changed = true)
                }
            } else {
                null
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

    @Suppress("UNUSED_PARAMETER")
    fun syncFromPanel(context: Context, baseUrl: String = ""): PanelSyncResponse? {
        return syncFromPanelLive(context)?.response
    }

    fun redeemServerByCode(
        context: Context,
        rawCode: String,
        currentConfig: VpnConfig
    ): CodeRedeemResult {
        val cleanCode = rawCode.trim()
        if (cleanCode.isEmpty()) {
            return CodeRedeemResult.Failure("Ingresa el código corto del servidor")
        }

        val encoded = URLEncoder.encode(cleanCode, "UTF-8")
        val endpoint = "${buildPanelBaseUrl()}/api/public/server-code/$encoded"
        var conn: HttpURLConnection? = null
        var explicitErrorFromServer: String? = null

        try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2_800
                readTimeout = 3_500
                useCaches = false
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("User-Agent", "HC-YONI-Android")
            }
            val code = conn.responseCode
            if (code in 200..299) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val root = JSONObject(body)
                if (!root.optBoolean("ok", true)) {
                    val err = root.optString("error", "")
                        .ifBlank { root.optString("message", "Código inválido o vencido") }
                    return CodeRedeemResult.Failure(err)
                }

                val srvObj = root.optJSONObject("server") ?: root
                val srv = PanelSyncResponse.parseServerObject(srvObj, 0)
                if (srv != null) {
                    val latestPanel = syncFromPanelLive(context)?.response ?: loadCached(context)
                    val customUser = root.optString("username", "").trim()
                    val customPass = root.optString("password", "")
                    val customPrivKey = root.optString("privateKey", "")
                    val customLockedHwid = root.optString("lockedHwid", "").trim()
                    val customExpiry = root.optLong("expiryDateMillis", 0L).takeIf { it > 0L }
                        ?: srv.expiryDateMillis
                    val customBanner = root.optString("banner", "").ifBlank { srv.banner }
                    val isPrivate = root.optBoolean("isPrivate", false) ||
                        root.optBoolean("hiddenFromPublicList", false)
                    val existsInPublic = latestPanel.servers.any { it.id == srv.id }

                    val hasPerCodeOverrides = customUser.isNotEmpty() ||
                        customPass.isNotEmpty() ||
                        customPrivKey.isNotEmpty() ||
                        customLockedHwid.isNotEmpty() ||
                        isPrivate ||
                        !existsInPublic

                    return if (hasPerCodeOverrides) {
                        val effectiveCreator = srv.creatorTag
                            .ifBlank { latestPanel.creatorTag }
                            .ifBlank { currentConfig.creatorTag }
                        val customCfg = srv.toVpnConfig(currentConfig).copy(
                            usePanelMode = false,
                            selectedPanelServerId = "",
                            username = if (srv.forceHwidAuth) "" else customUser,
                            password = if (srv.forceHwidAuth) "" else customPass,
                            privateKey = if (srv.forceHwidAuth) "" else customPrivKey,
                            useHwidWhenEmpty = true,
                            lockPayload = true,
                            lockServerAndProxy = true,
                            lockCredentials = srv.forceHwidAuth || srv.lockCredentials || customUser.isNotEmpty(),
                            lockedHwid = customLockedHwid,
                            expiryDateMillis = customExpiry,
                            configNote = customBanner,
                            creatorTag = effectiveCreator
                        )
                        CodeRedeemResult.Success(
                            server = srv,
                            customConfig = customCfg,
                            isPublicPanelServer = false,
                            latestPanel = latestPanel
                        )
                    } else {
                        CodeRedeemResult.Success(
                            server = srv,
                            customConfig = null,
                            isPublicPanelServer = true,
                            latestPanel = latestPanel
                        )
                    }
                }
            } else if (code in listOf(400, 403, 410)) {
                val errBody = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                explicitErrorFromServer = try {
                    val errObj = JSONObject(errBody)
                    errObj.optString("error", "").ifBlank { errObj.optString("message", "") }
                } catch (_: Exception) {
                    ""
                }.ifBlank { "Código vencido o no autorizado" }
            }
        } catch (_: Exception) {
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }

        if (!explicitErrorFromServer.isNullOrBlank()) {
            return CodeRedeemResult.Failure(explicitErrorFromServer)
        }

        val freshPanel = syncFromPanelLive(context)?.response ?: loadCached(context)
        val matched = freshPanel.servers.firstOrNull {
            it.shortCode.equals(cleanCode, ignoreCase = true) ||
                it.id.equals(cleanCode, ignoreCase = true) ||
                it.name.equals(cleanCode, ignoreCase = true)
        }

        return if (matched != null) {
            CodeRedeemResult.Success(
                server = matched,
                customConfig = null,
                isPublicPanelServer = true,
                latestPanel = freshPanel
            )
        } else {
            CodeRedeemResult.Failure("No se encontró ningún servidor con el código '$cleanCode'")
        }
    }

    fun loadCached(context: Context): PanelSyncResponse {
        lastParsedResponse?.let { return it }
        val raw = readRawCacheFromDisk(context) ?: return PanelSyncResponse()
        return try {
            PanelSyncResponse.fromJson(raw).also {
                lastRawJson = raw
                lastParsedResponse = it
            }
        } catch (_: Exception) {
            PanelSyncResponse()
        }
    }

    fun resolveActivePanelServer(current: VpnConfig, panel: PanelSyncResponse): VpnConfig {
        if (!current.usePanelMode || current.selectedPanelServerId.isBlank()) return current
        val latest = panel.servers.firstOrNull { it.id == current.selectedPanelServerId } ?: return current
        val effectiveCreator = latest.creatorTag
            .ifBlank { panel.creatorTag }
            .ifBlank { current.creatorTag }
        return latest.toVpnConfig(current).copy(
            usePanelMode = true,
            selectedPanelServerId = latest.id,
            useHwidWhenEmpty = true,
            creatorTag = effectiveCreator
        )
    }

    fun hasServerChanged(current: VpnConfig, latest: PanelServerItem): Boolean {
        val refreshed = latest.toVpnConfig(current).copy(
            usePanelMode = true,
            selectedPanelServerId = latest.id
        )
        return refreshed != current
    }

    private fun readRawCacheFromDisk(context: Context): String? {
        val file = File(context.applicationContext.filesDir, CACHE_FILE)
        return synchronized(cacheLock) {
            try {
                if (file.exists()) file.readText(Charsets.UTF_8) else null
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun saveCache(context: Context, rawJson: String) {
        val dir = context.applicationContext.filesDir
        val target = File(dir, CACHE_FILE)
        synchronized(cacheLock) {
            try {
                val tmp = File(dir, "$CACHE_FILE.tmp")
                tmp.writeText(rawJson, Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    target.writeText(rawJson, Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (_: Exception) {
            }
        }
    }

    fun downloadApkUpdate(
        context: Context,
        downloadUrl: String,
        onProgress: (Int) -> Unit
    ): File {
        val dir = File(context.applicationContext.filesDir, "updates").apply { mkdirs() }
        val outFile = File(dir, "hc-yoni-update.apk")
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = 10_000
                readTimeout = 20_000
            }
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("Error de descarga (${conn.responseCode})")
            }
            val total = conn.contentLengthLong.coerceAtLeast(1L)
            var downloaded = 0L
            conn.inputStream.use { input ->
                FileOutputStream(outFile).use { output ->
                    val buf = ByteArray(16_384)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        downloaded += n
                        val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                        onProgress(pct)
                    }
                    output.flush()
                }
            }
            return outFile
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }
}
