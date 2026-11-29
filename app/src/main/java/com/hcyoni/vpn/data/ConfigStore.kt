package com.hcyoni.vpn.data

import android.content.Context
import com.hcyoni.vpn.model.VpnConfig
import java.io.File

object ConfigStore {
    private const val PREFS_NAME = "hc_yoni_prefs"
    private const val KEY_CONFIG_JSON = "active_config_json"
    private const val KEY_WAS_CONNECTED = "was_connected"
    private const val KEY_LAST_CREATOR_BANNER = "last_creator_banner"

    private val fileLock = Any()

    fun saveConfig(context: Context, config: VpnConfig) {
        val json = config.toJson(includeSecrets = true)
        writeFileAtomic(File(context.filesDir, "hc_yoni_config.json"), json)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CONFIG_JSON, json)
            .apply()
    }

    fun loadConfig(context: Context): VpnConfig {
        val file = File(context.filesDir, "hc_yoni_config.json")
        val raw = synchronized(fileLock) {
            if (file.exists()) {
                try {
                    file.readText(Charsets.UTF_8)
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }
        } ?: context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CONFIG_JSON, null)
            ?: return VpnConfig()

        return try {
            VpnConfig.fromJson(raw)
        } catch (_: Exception) {
            VpnConfig()
        }
    }

    fun setLastConnected(context: Context, connected: Boolean) {
        writeFileAtomic(File(context.filesDir, "hc_yoni_last_conn.flag"), if (connected) "1" else "0")
    }

    fun wasLastConnected(context: Context): Boolean {
        val f = File(context.filesDir, "hc_yoni_last_conn.flag")
        return synchronized(fileLock) {
            if (f.exists()) {
                try {
                    f.readText(Charsets.UTF_8).trim() == "1"
                } catch (_: Exception) {
                    false
                }
            } else {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getBoolean(KEY_WAS_CONNECTED, false)
            }
        }
    }

    fun saveLastCreatorBanner(context: Context, bannerText: String) {
        writeFileAtomic(File(context.filesDir, "hc_yoni_last_banner.txt"), bannerText)
    }

    fun loadLastCreatorBanner(context: Context): String {
        val f = File(context.filesDir, "hc_yoni_last_banner.txt")
        return synchronized(fileLock) {
            if (f.exists()) {
                try {
                    f.readText(Charsets.UTF_8)
                } catch (_: Exception) {
                    ""
                }
            } else {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(KEY_LAST_CREATOR_BANNER, "").orEmpty()
            }
        }
    }

    fun saveLastCreatorTag(context: Context, tag: String) {
        writeFileAtomic(File(context.filesDir, "hc_yoni_last_creator.txt"), tag)
    }

    fun loadLastCreatorTag(context: Context): String {
        val f = File(context.filesDir, "hc_yoni_last_creator.txt")
        return synchronized(fileLock) {
            if (f.exists()) {
                try {
                    f.readText(Charsets.UTF_8).trim()
                } catch (_: Exception) {
                    ""
                }
            } else {
                ""
            }
        }
    }

    private fun writeFileAtomic(target: File, content: String) {
        synchronized(fileLock) {
            try {
                val tmp = File(target.parentFile, "${target.name}.tmp")
                tmp.writeText(content, Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    target.writeText(content, Charsets.UTF_8)
                }
            } catch (_: Exception) {
            }
        }
    }
}
