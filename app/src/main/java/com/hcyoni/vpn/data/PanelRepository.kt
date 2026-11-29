package com.hcyoni.vpn.data

import android.content.Context
import com.hcyoni.vpn.model.PanelSyncResponse
import com.hcyoni.vpn.model.PanelTheme
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

object PanelRepository {

    const val DEFAULT_PANEL_URL = "http://142.249.120.240:8090"
    private const val CACHE_FILE = "panel_sync_cache.json"

    val BUILTIN_THEMES: List<PanelTheme> = listOf(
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
            id = "galaxy_4k",
            name = "Galaxia Cósmica 4K",
            bgStart = "#040212",
            bgEnd = "#1E0B4B",
            cardColor = "#140B33",
            accentPrimary = "#C084FC",
            accentSecondary = "#38BDF8",
            effect = "stars",
            isBuiltIn = true
        ),
        PanelTheme(
            id = "christmas_4k",
            name = "Navidad Festiva 4K",
            bgStart = "#061911",
            bgEnd = "#2A0812",
            cardColor = "#10261D",
            accentPrimary = "#00FFA3",
            accentSecondary = "#FFD700",
            effect = "snow",
            isBuiltIn = true
        ),
        PanelTheme(
            id = "matrix_4k",
            name = "Matrix Verde 4K",
            bgStart = "#020704",
            bgEnd = "#072210",
            cardColor = "#0A1B10",
            accentPrimary = "#00FF66",
            accentSecondary = "#00E5FF",
            effect = "grid",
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
            effect = "stars",
            isBuiltIn = true
        )
    )

    fun getAllThemes(panelResponse: PanelSyncResponse): List<PanelTheme> {
        val merged = LinkedHashMap<String, PanelTheme>()
        BUILTIN_THEMES.forEach { merged[it.id] = it }
        panelResponse.themes.forEach { merged[it.id] = it }
        return merged.values.toList()
    }

    fun resolveTheme(panelResponse: PanelSyncResponse, themeId: String): PanelTheme {
        return getAllThemes(panelResponse).firstOrNull { it.id == themeId }
            ?: BUILTIN_THEMES.first()
    }

    fun syncFromPanel(context: Context, baseUrl: String): PanelSyncResponse? {
        val cleanBase = baseUrl.trim().trimEnd('/')
        if (cleanBase.isBlank()) return null

        val endpoint = "$cleanBase/api/public/app-sync"
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 3_000
                readTimeout = 4_000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "HC-YONI-Android")
            }
            if (conn.responseCode in 200..299) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val parsed = PanelSyncResponse.fromJson(body)
                saveCache(context, body)
                parsed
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

    fun loadCached(context: Context): PanelSyncResponse {
        val file = File(context.filesDir, CACHE_FILE)
        if (!file.exists()) return PanelSyncResponse()
        return try {
            PanelSyncResponse.fromJson(file.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            PanelSyncResponse()
        }
    }

    private fun saveCache(context: Context, rawJson: String) {
        try {
            File(context.filesDir, CACHE_FILE).writeText(rawJson, Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }

    fun downloadApkUpdate(
        context: Context,
        downloadUrl: String,
        onProgress: (Int) -> Unit
    ): File {
        val dir = File(context.filesDir, "updates").apply { mkdirs() }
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
                throw IllegalStateException("Servidor devolvió código ${conn.responseCode}")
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
