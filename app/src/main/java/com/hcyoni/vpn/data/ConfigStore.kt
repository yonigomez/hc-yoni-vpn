package com.hcyoni.vpn.data

import android.content.Context
import com.hcyoni.vpn.model.VpnConfig

object ConfigStore {
    private const val PREFS_NAME = "hc_yoni_prefs"
    private const val KEY_CONFIG_JSON = "active_config_json"
    private const val KEY_WAS_CONNECTED = "was_connected"
    private const val KEY_LAST_CREATOR_BANNER = "last_creator_banner"
    private const val KEY_LAST_CREATOR_TAG = "last_creator_tag"
    private const val KEY_PANEL_URL = "panel_base_url"
    private const val KEY_ACTIVE_THEME = "active_theme_id"
    private const val KEY_SEEN_NOTICES = "seen_notice_ids"

    fun saveConfig(context: Context, config: VpnConfig) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CONFIG_JSON, config.toJson(includeSecrets = true))
            .apply()
    }

    fun loadConfig(context: Context): VpnConfig {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CONFIG_JSON, null) ?: return VpnConfig()
        return try {
            VpnConfig.fromJson(raw)
        } catch (_: Exception) {
            VpnConfig()
        }
    }

    fun setLastConnected(context: Context, connected: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_WAS_CONNECTED, connected)
            .apply()
    }

    fun wasLastConnected(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_WAS_CONNECTED, false)
    }

    fun saveLastCreatorBanner(context: Context, bannerText: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_CREATOR_BANNER, bannerText)
            .apply()
    }

    fun loadLastCreatorBanner(context: Context): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_CREATOR_BANNER, "").orEmpty()
    }

    fun saveLastCreatorTag(context: Context, tag: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_CREATOR_TAG, tag)
            .apply()
    }

    fun loadLastCreatorTag(context: Context): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_CREATOR_TAG, "").orEmpty()
    }

    fun savePanelUrl(context: Context, url: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PANEL_URL, url.trim().trimEnd('/'))
            .apply()
    }

    fun loadPanelUrl(context: Context): String {
        val saved = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PANEL_URL, "").orEmpty().trim()
        return saved.ifBlank { PanelRepository.DEFAULT_PANEL_URL }
    }

    fun saveActiveThemeId(context: Context, themeId: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ACTIVE_THEME, themeId)
            .apply()
    }

    fun loadActiveThemeId(context: Context): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_THEME, "cyber_neon") ?: "cyber_neon"
    }

    fun getSeenNoticeIds(context: Context): Set<String> {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(KEY_SEEN_NOTICES, emptySet()) ?: emptySet()
    }

    fun markNoticeSeen(context: Context, id: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val updated = (prefs.getStringSet(KEY_SEEN_NOTICES, emptySet()) ?: emptySet()).toMutableSet()
        updated.add(id)
        prefs.edit().putStringSet(KEY_SEEN_NOTICES, updated).apply()
    }
}
