package com.hcyoni.vpn.data

import android.content.Context
import com.hcyoni.vpn.model.VpnConfig
import com.hcyoni.vpn.util.BatteryAndSystemHelper
import com.hcyoni.vpn.util.SecurityAndDeviceHelper
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream

object ConfigStore {
    private const val PREFS_NAME = "hc_yoni_prefs"
    private const val KEY_CONFIG_JSON = "active_config_json"
    private const val KEY_WAS_CONNECTED = "was_connected"
    private const val KEY_LAST_CREATOR_BANNER = "last_creator_banner"
    private const val KEY_LAST_CREATOR_TAG = "last_creator_tag"
    private const val KEY_PANEL_URL = "panel_base_url"
    private const val KEY_ACTIVE_THEME = "active_theme_id"
    private const val KEY_USER_PICKED_THEME = "user_picked_theme"
    private const val KEY_SEEN_NOTICES = "seen_notice_ids"
    private const val KEY_TV_MODE = "tv_mode_enabled"
    private const val KEY_PROMPTED_ZTE_MOTO_DNS = "prompted_zte_moto_dns"
    private const val KEY_PROMPTED_BATTERY_ONCE = "prompted_battery_once"

    private const val FILE_ACTIVE_CONFIG = "active_config.json"
    private const val FILE_LAST_CONNECTED = "vpn_last_connected.flag"
    private const val FILE_SEEN_NOTICES = "seen_notices.json"
    private const val FILE_KNOWN_HOSTS = "ssh_known_hosts"

    private val fileLock = Any()

    fun saveConfig(context: Context, config: VpnConfig) {
        val ctx = context.applicationContext
        val plainJson = config.toJson(includeSecrets = true)
        val encrypted = SecurityAndDeviceHelper.encryptLocalStorage(ctx, plainJson)
        writeFileAtomic(File(ctx.filesDir, FILE_ACTIVE_CONFIG), encrypted)

        if (config.sshHost.isBlank()) {
            clearKnownSshHosts(ctx)
        }

        // Eliminar cualquier copia heredada en texto plano de SharedPreferences
        try {
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_PANEL_URL)
                .remove(KEY_CONFIG_JSON)
                .apply()
        } catch (_: Exception) {
        }
    }

    fun loadConfig(context: Context): VpnConfig {
        val ctx = context.applicationContext
        val file = File(ctx.filesDir, FILE_ACTIVE_CONFIG)
        val rawFromFile = readFileText(file)
        if (!rawFromFile.isNullOrBlank()) {
            return try {
                val trimmed = rawFromFile.trim()
                val json = SecurityAndDeviceHelper.decryptLocalStorage(ctx, trimmed)
                val parsed = VpnConfig.fromJson(json)
                if (trimmed.startsWith("{")) {
                    // Migración transparente de archivo en texto plano a formato cifrado
                    saveConfig(ctx, parsed)
                }
                parsed
            } catch (_: Exception) {
                VpnConfig(usePanelMode = isTvModeEnabled(ctx))
            }
        }

        val legacyRaw = try {
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_CONFIG_JSON, null)
        } catch (_: Exception) {
            null
        } ?: return VpnConfig(
            usePanelMode = isTvModeEnabled(ctx),
            autoStartOnBoot = isTvModeEnabled(ctx)
        )

        return try {
            val parsed = VpnConfig.fromJson(legacyRaw)
            saveConfig(ctx, parsed)
            parsed
        } catch (_: Exception) {
            VpnConfig(usePanelMode = isTvModeEnabled(ctx))
        }
    }

    fun getKnownSshHostsFile(context: Context): File {
        val file = File(context.applicationContext.filesDir, FILE_KNOWN_HOSTS)
        synchronized(fileLock) {
            if (!file.exists()) {
                try {
                    file.parentFile?.mkdirs()
                    file.createNewFile()
                } catch (_: Exception) {
                }
            }
        }
        return file
    }

    fun clearKnownSshHosts(context: Context) {
        val file = File(context.applicationContext.filesDir, FILE_KNOWN_HOSTS)
        synchronized(fileLock) {
            try {
                if (file.exists()) file.writeText("", Charsets.UTF_8)
            } catch (_: Exception) {
            }
        }
    }

    fun isTvModeEnabled(context: Context): Boolean {
        val ctx = context.applicationContext
        return try {
            val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.contains(KEY_TV_MODE)) {
                prefs.getBoolean(KEY_TV_MODE, false)
            } else {
                BatteryAndSystemHelper.isTvDevice(ctx)
            }
        } catch (_: Exception) {
            false
        }
    }

    fun setTvModeEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_TV_MODE, enabled)
            .apply()
    }

    fun hasPromptedZteMotoDns(context: Context): Boolean {
        return try {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_PROMPTED_ZTE_MOTO_DNS, false)
        } catch (_: Exception) {
            false
        }
    }

    fun markPromptedZteMotoDns(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PROMPTED_ZTE_MOTO_DNS, true)
            .apply()
    }

    fun hasPromptedBatteryOnce(context: Context): Boolean {
        return try {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_PROMPTED_BATTERY_ONCE, false)
        } catch (_: Exception) {
            false
        }
    }

    fun markPromptedBatteryOnce(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PROMPTED_BATTERY_ONCE, true)
            .apply()
    }

    fun setLastConnected(context: Context, connected: Boolean) {
        val ctx = context.applicationContext
        writeFileAtomic(File(ctx.filesDir, FILE_LAST_CONNECTED), if (connected) "1" else "0")
        try {
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_WAS_CONNECTED, connected)
                .commit()
        } catch (_: Exception) {
        }
    }

    fun wasLastConnected(context: Context): Boolean {
        val ctx = context.applicationContext
        val file = File(ctx.filesDir, FILE_LAST_CONNECTED)
        val raw = readFileText(file)?.trim()
        if (raw == "1") return true
        if (raw == "0") return false

        return try {
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_WAS_CONNECTED, false)
        } catch (_: Exception) {
            false
        }
    }

    fun saveLastCreatorBanner(context: Context, bannerText: String) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_CREATOR_BANNER, bannerText)
            .apply()
    }

    fun loadLastCreatorBanner(context: Context): String {
        return context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_CREATOR_BANNER, "").orEmpty()
    }

    fun saveLastCreatorTag(context: Context, tag: String) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_CREATOR_TAG, tag)
            .apply()
    }

    fun loadLastCreatorTag(context: Context): String {
        return context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_CREATOR_TAG, "").orEmpty()
    }

    @Suppress("UNUSED_PARAMETER")
    fun savePanelUrl(context: Context, url: String) {
        try {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_PANEL_URL)
                .apply()
        } catch (_: Exception) {
        }
    }

    fun loadPanelUrl(context: Context): String {
        try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.contains(KEY_PANEL_URL)) {
                prefs.edit().remove(KEY_PANEL_URL).apply()
            }
        } catch (_: Exception) {
        }
        return ""
    }

    fun saveActiveThemeId(context: Context, themeId: String, fromUser: Boolean = false) {
        val editor = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ACTIVE_THEME, themeId)
        if (fromUser) {
            editor.putBoolean(KEY_USER_PICKED_THEME, true)
        }
        editor.apply()
    }

    fun isUserPickedTheme(context: Context): Boolean {
        return try {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_USER_PICKED_THEME, false)
        } catch (_: Exception) {
            false
        }
    }

    fun loadActiveThemeId(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_ACTIVE_THEME)) {
            return PanelRepository.DEFAULT_INSTALL_THEME_ID
        }
        return prefs.getString(KEY_ACTIVE_THEME, PanelRepository.DEFAULT_INSTALL_THEME_ID)
            ?: PanelRepository.DEFAULT_INSTALL_THEME_ID
    }

    fun getSeenNoticeIds(context: Context): Set<String> {
        val ctx = context.applicationContext
        val file = File(ctx.filesDir, FILE_SEEN_NOTICES)
        val raw = readFileText(file)
        if (!raw.isNullOrBlank()) {
            return try {
                val arr = JSONArray(raw)
                val out = HashSet<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val id = arr.optString(i, "").trim()
                    if (id.isNotEmpty()) out.add(id)
                }
                out
            } catch (_: Exception) {
                emptySet()
            }
        }

        val legacy = try {
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getStringSet(KEY_SEEN_NOTICES, emptySet()) ?: emptySet()
        } catch (_: Exception) {
            emptySet()
        }
        return HashSet(legacy)
    }

    fun markNoticeSeen(context: Context, id: String) {
        val cleanId = id.trim()
        if (cleanId.isEmpty()) return
        val ctx = context.applicationContext
        val current = getSeenNoticeIds(ctx).toMutableSet()
        if (current.add(cleanId)) {
            val arr = JSONArray()
            current.forEach { arr.put(it) }
            writeFileAtomic(File(ctx.filesDir, FILE_SEEN_NOTICES), arr.toString())
        }
    }

    private fun writeFileAtomic(target: File, content: String) {
        synchronized(fileLock) {
            try {
                target.parentFile?.mkdirs()
                val tmp = File(target.parentFile, "${target.name}.tmp")
                FileOutputStream(tmp).use { fos ->
                    fos.write(content.toByteArray(Charsets.UTF_8))
                    fos.flush()
                    try {
                        fos.fd.sync()
                    } catch (_: Exception) {
                    }
                }
                if (!tmp.renameTo(target)) {
                    target.writeText(content, Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun readFileText(target: File): String? {
        synchronized(fileLock) {
            return try {
                if (target.exists()) target.readText(Charsets.UTF_8) else null
            } catch (_: Exception) {
                null
            }
        }
    }
}
