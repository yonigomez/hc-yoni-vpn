package com.hcyoni.vpn.ui

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import com.hcyoni.vpn.data.ConfigStore
import com.hcyoni.vpn.data.PanelRepository
import com.hcyoni.vpn.data.PanelSyncWorker
import com.hcyoni.vpn.databinding.ActivitySplashBinding
import com.hcyoni.vpn.util.PanelNotificationHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class SplashActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySplashBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivitySplashBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.ivSplashLogo.clipToOutline = true

        PanelNotificationHelper.ensureChannel(this)
        PanelSyncWorker.schedulePeriodicSync(this)

        val cachedPanel = PanelRepository.loadCached(this)
        val activeTheme = PanelRepository.resolveTheme(cachedPanel, ConfigStore.loadActiveThemeId(this))
        binding.splashBg.applyTheme(activeTheme)

        lifecycleScope.launch {
            val startedMs = System.currentTimeMillis()

            val fresh = withTimeoutOrNull(2_600L) {
                withContext(Dispatchers.IO) {
                    PanelRepository.syncFromPanel(this@SplashActivity)
                }
            }

            if (fresh != null) {
                PanelRepository.applyPanelDefaultThemeIfNew(this@SplashActivity, fresh)
                val current = ConfigStore.loadConfig(this@SplashActivity)
                val resolved = PanelRepository.resolveActivePanelServer(current, fresh)
                if (resolved != current) {
                    ConfigStore.saveConfig(this@SplashActivity, resolved)
                }
                PanelNotificationHelper.dispatchSystemNoticesIfNeeded(this@SplashActivity, fresh.notices)
            }

            val elapsed = System.currentTimeMillis() - startedMs
            if (elapsed < 950L) {
                delay(950L - elapsed)
            }

            startActivity(Intent(this@SplashActivity, MainActivity::class.java))
            finish()
        }
    }
}
