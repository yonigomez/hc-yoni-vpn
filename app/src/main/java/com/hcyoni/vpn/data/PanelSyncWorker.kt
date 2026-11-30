package com.hcyoni.vpn.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.hcyoni.vpn.util.PanelNotificationHelper
import java.util.concurrent.TimeUnit

class PanelSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val fresh = PanelRepository.syncFromPanel(ctx)
        if (fresh != null) {
            PanelRepository.applyPanelDefaultThemeIfNew(ctx, fresh)

            val current = ConfigStore.loadConfig(ctx)
            val resolved = PanelRepository.resolveActivePanelServer(current, fresh)
            if (resolved != current) {
                ConfigStore.saveConfig(ctx, resolved)
            }

            PanelNotificationHelper.dispatchSystemNoticesIfNeeded(ctx, fresh.notices)
        }
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "hc_yoni_panel_background_sync"

        fun schedulePeriodicSync(context: Context) {
            try {
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()

                val request = PeriodicWorkRequestBuilder<PanelSyncWorker>(15, TimeUnit.MINUTES)
                    .setConstraints(constraints)
                    .build()

                WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                    WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request
                )
            } catch (_: Exception) {
            }
        }
    }
}
