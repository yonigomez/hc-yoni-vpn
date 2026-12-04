package com.hcyoni.vpn.vpn

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.hcyoni.vpn.data.ConfigStore
import com.hcyoni.vpn.model.VpnState
import org.json.JSONObject
import java.io.File

class VpnWatchdogReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val ctx = context.applicationContext
        if (!ConfigStore.wasLastConnected(ctx)) {
            cancelWatchdog(ctx)
            return
        }

        if (VpnService.prepare(ctx) != null) {
            return
        }

        val config = ConfigStore.loadConfig(ctx)
        if (config.sshHost.isBlank()) {
            cancelWatchdog(ctx)
            return
        }

        if (!isTunnelProcessAlive(ctx)) {
            val reviveIntent = Intent(ctx, HcYoniVpnService::class.java).apply {
                action = HcYoniVpnService.ACTION_CONNECT
                putExtra(HcYoniVpnService.EXTRA_CONFIG_JSON, config.toJson(includeSecrets = true))
            }
            try {
                ContextCompat.startForegroundService(ctx, reviveIntent)
            } catch (_: Throwable) {
            }
        }

        scheduleWatchdog(ctx)
    }

    private fun isTunnelProcessAlive(ctx: Context): Boolean {
        val stateFile = File(ctx.filesDir, "vpn_state_snapshot.json")
        if (!stateFile.exists()) return false
        return try {
            val obj = JSONObject(stateFile.readText(Charsets.UTF_8))
            val pid = obj.optInt("pid", -1)
            val stName = obj.optString("state", VpnState.DISCONNECTED.name)
            val st = VpnState.entries.firstOrNull { it.name == stName } ?: VpnState.DISCONNECTED
            if (pid <= 0 || !st.isActiveTunnel()) {
                false
            } else {
                val cmdFile = File("/proc/$pid/cmdline")
                cmdFile.exists() && cmdFile.readText(Charsets.UTF_8).contains(ctx.packageName)
            }
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        private const val ACTION_WATCHDOG = "com.hcyoni.vpn.ACTION_VPN_WATCHDOG"
        private const val REQUEST_CODE = 7309
        private const val INTERVAL_MS = 180_000L

        fun scheduleWatchdog(context: Context) {
            val ctx = context.applicationContext
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = buildPendingIntent(ctx)
            val triggerAt = SystemClock.elapsedRealtime() + INTERVAL_MS
            try {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            } catch (_: Throwable) {
            }
        }

        fun cancelWatchdog(context: Context) {
            val ctx = context.applicationContext
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            try {
                am.cancel(buildPendingIntent(ctx))
            } catch (_: Throwable) {
            }
        }

        private fun buildPendingIntent(ctx: Context): PendingIntent {
            val intent = Intent(ctx, VpnWatchdogReceiver::class.java).apply {
                action = ACTION_WATCHDOG
            }
            return PendingIntent.getBroadcast(
                ctx,
                REQUEST_CODE,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }
    }
}
