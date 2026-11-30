package com.hcyoni.vpn.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import androidx.core.content.ContextCompat
import com.hcyoni.vpn.data.ConfigStore
import com.hcyoni.vpn.data.PanelRepository

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != "android.intent.action.QUICKBOOT_POWERON" &&
            action != "com.htc.intent.action.QUICKBOOT_POWERON"
        ) {
            return
        }

        val isTv = ConfigStore.isTvModeEnabled(context)
        var config = ConfigStore.loadConfig(context)
        val cachedPanel = PanelRepository.loadCached(context)

        if (config.usePanelMode && config.selectedPanelServerId.isNotBlank()) {
            config = PanelRepository.resolveActivePanelServer(config, cachedPanel)
        } else if (isTv && config.sshHost.isBlank()) {
            val firstServer = cachedPanel.servers.firstOrNull()
            if (firstServer != null) {
                config = firstServer.toVpnConfig(config).copy(
                    usePanelMode = true,
                    selectedPanelServerId = firstServer.id,
                    useHwidWhenEmpty = true,
                    autoStartOnBoot = true,
                    creatorTag = firstServer.creatorTag.ifBlank { cachedPanel.creatorTag }
                )
                ConfigStore.saveConfig(context, config)
            }
        }

        val shouldAutoStart = if (isTv) {
            config.sshHost.isNotBlank()
        } else {
            config.autoStartOnBoot && ConfigStore.wasLastConnected(context) && config.sshHost.isNotBlank()
        }
        if (!shouldAutoStart) return

        if (VpnService.prepare(context) != null) return

        val serviceIntent = Intent(context, HcYoniVpnService::class.java).apply {
            this.action = HcYoniVpnService.ACTION_CONNECT
            putExtra(HcYoniVpnService.EXTRA_CONFIG_JSON, config.toJson(includeSecrets = true))
        }
        try {
            ContextCompat.startForegroundService(context, serviceIntent)
        } catch (_: Throwable) {
        }
    }
}
