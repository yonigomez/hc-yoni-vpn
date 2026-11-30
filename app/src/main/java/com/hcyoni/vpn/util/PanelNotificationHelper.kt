package com.hcyoni.vpn.util

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.hcyoni.vpn.R
import com.hcyoni.vpn.model.PanelNotice
import com.hcyoni.vpn.ui.MainActivity
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream

object PanelNotificationHelper {

    const val EXTRA_OPEN_NOTICES = "extra_open_notices"
    private const val CHANNEL_ID = "hc_yoni_panel_notices_channel"
    private const val CHANNEL_NAME = "Avisos y Noticias HC YONI"
    private const val FILE_NOTIFIED_SYSTEM = "notified_system_notices.json"

    private val lock = Any()

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Avisos importantes y novedades enviadas para usuarios de HC YONI"
            enableLights(true)
            enableVibration(true)
            setShowBadge(true)
        }
        nm.createNotificationChannel(channel)
    }

    fun dispatchSystemNoticesIfNeeded(context: Context, notices: List<PanelNotice>) {
        if (notices.isEmpty()) return
        val ctx = context.applicationContext

        val eligible = notices.filter {
            it.deliveryMode == "system" || it.deliveryMode == "both"
        }
        if (eligible.isEmpty()) return

        val notifiedIds = loadNotifiedIds(ctx).toMutableSet()
        val pending = eligible.filter { !notifiedIds.contains(it.id) }
        if (pending.isEmpty()) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                ctx,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        ensureChannel(ctx)
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return

        // Marcar todos los pendientes para evitar ráfagas repetidas
        pending.forEach { notifiedIds.add(it.id) }
        saveNotifiedIds(ctx, notifiedIds)

        // Mostrar hasta los 3 avisos nuevos más recientes como notificaciones normales del sistema
        for (notice in pending.take(3)) {
            val notifId = 2000 + Math.floorMod(notice.id.hashCode(), 40_000)

            val openAppIntent = Intent(ctx, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(EXTRA_OPEN_NOTICES, true)
            }
            val contentPi = PendingIntent.getActivity(
                ctx,
                notifId,
                openAppIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

            val builder = NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_vpn_notification)
                .setContentTitle(notice.title.ifBlank { ctx.getString(R.string.app_name) })
                .setContentText(notice.message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(notice.message))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setAutoCancel(true)
                .setContentIntent(contentPi)

            if (notice.linkUrl.startsWith("http", ignoreCase = true)) {
                val linkIntent = Intent(Intent.ACTION_VIEW, Uri.parse(notice.linkUrl)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val linkPi = PendingIntent.getActivity(
                    ctx,
                    notifId + 50_000,
                    linkIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                builder.addAction(0, "Abrir enlace", linkPi)
            }

            try {
                nm.notify(notifId, builder.build())
            } catch (_: SecurityException) {
            }
        }
    }

    private fun loadNotifiedIds(ctx: Context): Set<String> {
        val f = File(ctx.filesDir, FILE_NOTIFIED_SYSTEM)
        synchronized(lock) {
            if (!f.exists()) return emptySet()
            return try {
                val arr = JSONArray(f.readText(Charsets.UTF_8))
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
    }

    private fun saveNotifiedIds(ctx: Context, ids: Set<String>) {
        val f = File(ctx.filesDir, FILE_NOTIFIED_SYSTEM)
        val arr = JSONArray()
        ids.forEach { arr.put(it) }
        synchronized(lock) {
            try {
                val tmp = File(ctx.filesDir, "$FILE_NOTIFIED_SYSTEM.tmp")
                FileOutputStream(tmp).use { fos ->
                    fos.write(arr.toString().toByteArray(Charsets.UTF_8))
                    fos.flush()
                }
                if (!tmp.renameTo(f)) {
                    f.writeText(arr.toString(), Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (_: Exception) {
            }
        }
    }
}
