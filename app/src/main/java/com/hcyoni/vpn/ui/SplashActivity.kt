package com.hcyoni.vpn.ui

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import com.hcyoni.vpn.data.ConfigStore
import com.hcyoni.vpn.data.PanelRepository
import com.hcyoni.vpn.databinding.ActivitySplashBinding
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

        val cachedPanel = PanelRepository.loadCached(this)
        val activeTheme = PanelRepository.resolveTheme(cachedPanel, ConfigStore.loadActiveThemeId(this))
        binding.splashBg.applyTheme(activeTheme)

        lifecycleScope.launch {
            val startedMs = System.currentTimeMillis()
            val panelUrl = ConfigStore.loadPanelUrl(this@SplashActivity)

            withTimeoutOrNull(2_600L) {
                withContext(Dispatchers.IO) {
                    PanelRepository.syncFromPanel(this@SplashActivity, panelUrl)
                }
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
