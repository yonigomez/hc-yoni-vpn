package com.hcyoni.vpn.ui

import android.Manifest
import android.animation.ObjectAnimator
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.method.LinkMovementMethod
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.LinearInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.text.HtmlCompat
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayoutMediator
import com.hcyoni.vpn.BuildConfig
import com.hcyoni.vpn.R
import com.hcyoni.vpn.data.ConfigStore
import com.hcyoni.vpn.data.PanelRepository
import com.hcyoni.vpn.data.PanelSyncWorker
import com.hcyoni.vpn.data.VpnStateBus
import com.hcyoni.vpn.databinding.ActivityMainBinding
import com.hcyoni.vpn.databinding.PageBannerBinding
import com.hcyoni.vpn.databinding.PageConnectionBinding
import com.hcyoni.vpn.databinding.PageLogsBinding
import com.hcyoni.vpn.databinding.PagePayloadBinding
import com.hcyoni.vpn.model.LogEntry
import com.hcyoni.vpn.model.LogLevel
import com.hcyoni.vpn.model.PanelServerItem
import com.hcyoni.vpn.model.PanelSyncResponse
import com.hcyoni.vpn.model.PanelTheme
import com.hcyoni.vpn.model.TrafficStats
import com.hcyoni.vpn.model.VpnConfig
import com.hcyoni.vpn.model.VpnState
import com.hcyoni.vpn.util.BatteryAndSystemHelper
import com.hcyoni.vpn.util.PanelNotificationHelper
import com.hcyoni.vpn.util.SecurityAndDeviceHelper
import com.hcyoni.vpn.vpn.HcYoniVpnService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private data class TabPageItem(
        val id: Long,
        val title: String,
        val view: View
    )

    private lateinit var binding: ActivityMainBinding
    private lateinit var bannerBinding: PageBannerBinding
    private lateinit var connBinding: PageConnectionBinding
    private lateinit var payloadBinding: PagePayloadBinding
    private lateinit var logsBinding: PageLogsBinding

    private var activeConfig: VpnConfig = VpnConfig()
    private var panelData: PanelSyncResponse = PanelSyncResponse()
    private var myHwid: String = ""
    private var lastBannerContent = ""
    private var selectedServerCategory: String = "Todos"
    private var serverSearchQuery: String = ""

    private var activePrimaryColor: Int = Color.CYAN
    private var activeSecondaryColor: Int = Color.GREEN

    private var tabPages: List<TabPageItem> = emptyList()
    private var pagerAdapter: RecyclerView.Adapter<RecyclerView.ViewHolder>? = null
    private var showingBannerTab = false
    private var tabOrderTvMode = false
    private var syncedDuringCurrentVpn = false
    private var userDisconnectedManually = false
    private var isSyncInProgress = false
    private var activeSyncIsSilent = true
    private var syncTokenCounter = 0L
    private var activeSyncToken = 0L
    private var activeSyncJob: Job? = null
    private var refreshIconAnimator: ObjectAnimator? = null
    private var isManualRefreshAnimating = false
    private var pendingBatteryPromptOnStart = false
    private var tvFocusListener: ViewTreeObserver.OnGlobalFocusChangeListener? = null
    private var lastShownAuthErrorKey = ""

    private var pendingExportConfig: VpnConfig? = null
    private var pendingExportPassword: String = ""

    private val ipcReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            VpnStateBus.syncFromDisk(this@MainActivity, onlyLogs = false)
        }
    }

    private val vpnPermLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == RESULT_OK) startVpnService()
        else showMsg("Debes aceptar el permiso VPN para conectar")
    }

    private val batteryOptLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        updateDeviceOptimizerButtonLabel()
        launchVpnPermissionOrStart()
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            PanelNotificationHelper.dispatchSystemNoticesIfNeeded(this, panelData.notices)
        }
        val allowBat = pendingBatteryPromptOnStart
        pendingBatteryPromptOnStart = false
        prepareAndStartVpn(allowBatteryPrompt = allowBat)
    }

    private val hostCheckerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode != RESULT_OK) return@registerForActivityResult
        val data = res.data ?: return@registerForActivityResult
        val type = data.getStringExtra(HostCheckerActivity.RESULT_TYPE).orEmpty()
        val host = data.getStringExtra(HostCheckerActivity.RESULT_HOST).orEmpty()
        val port = data.getIntExtra(HostCheckerActivity.RESULT_PORT, 80)
        val payload = data.getStringExtra(HostCheckerActivity.RESULT_PAYLOAD).orEmpty()
        val useTls = data.getBooleanExtra(HostCheckerActivity.RESULT_USE_TLS, false)

        val current = collectConfigFromUi()
        when (type) {
            HostCheckerActivity.RESULT_SNI -> {
                if (!current.lockServerAndProxy && !current.usePanelMode && host.isNotBlank()) {
                    val updated = current.copy(useTls = true, sniHost = host)
                    ConfigStore.saveConfig(this, updated)
                    applyConfigToUi(updated)
                    switchToConnectionTab()
                    showMsg("SNI aplicado: $host")
                }
            }
            HostCheckerActivity.RESULT_PROXY -> {
                val canProxy = (!current.lockServerAndProxy || current.unlockProxy) && !current.usePanelMode
                if (canProxy && host.isNotBlank()) {
                    val updated = current.copy(proxyHost = host, proxyPort = port)
                    ConfigStore.saveConfig(this, updated)
                    applyConfigToUi(updated)
                    switchToConnectionTab()
                    showMsg("Proxy aplicado: $host:$port")
                }
            }
            HostCheckerActivity.RESULT_TYPE_PAYLOAD -> {
                if (!current.lockPayload && !current.usePanelMode && payload.isNotBlank()) {
                    var updated = current.copy(payload = payload)
                    if (!current.lockServerAndProxy) {
                        if (useTls) {
                            updated = updated.copy(useTls = true, sniHost = updated.sniHost.ifBlank { host })
                        } else if (updated.useTls) {
                            updated = updated.copy(useTls = false)
                        }
                    }
                    ConfigStore.saveConfig(this, updated)
                    applyConfigToUi(updated)
                    switchToPayloadTab()
                    showMsg("Payload aplicado desde Buscador Pro")
                }
            }
        }
    }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) importFromUriCheckingState(uri)
    }

    private val exportSafLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val cfg = pendingExportConfig ?: return@registerForActivityResult
        if (uri == null) return@registerForActivityResult
        try {
            val encrypted = SecurityAndDeviceHelper.encryptYoniConfig(cfg, pendingExportPassword)
            contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(encrypted) }
            showMsg("Archivo .yoni guardado en carpeta elegida")
        } catch (e: Exception) {
            showMsg("Error al exportar: ${e.message}")
        } finally {
            pendingExportConfig = null
            pendingExportPassword = ""
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        bannerBinding = PageBannerBinding.inflate(layoutInflater)
        connBinding = PageConnectionBinding.inflate(layoutInflater)
        payloadBinding = PagePayloadBinding.inflate(layoutInflater)
        logsBinding = PageLogsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        VpnStateBus.attachUiContext(this)
        VpnStateBus.syncFromDisk(this, onlyLogs = false)

        PanelNotificationHelper.ensureChannel(this)
        PanelSyncWorker.schedulePeriodicSync(this)

        myHwid = SecurityAndDeviceHelper.getDeviceHwid(this)
        SaveAndDialogsHelper.configureBannerWebView(bannerBinding.webBannerPage, this)
        binding.ivDrawerLogo.clipToOutline = true

        logsBinding.tvLogs.movementMethod = LinkMovementMethod.getInstance()
        logsBinding.tvLogs.linksClickable = true

        applyInsets()
        initSwipePages()
        initPayloadControls()
        initHostAutoParser()
        initPanelServersTouchAndSearch()
        initClickEvents()
        initTvNavigationHooks()

        panelData = PanelRepository.loadCached(this)
        applySavedTheme()

        val tvAutoOn = ConfigStore.isTvModeEnabled(this)
        var initialConfig = reconcileConfigWithTunnel(ConfigStore.loadConfig(this))
        if (tvAutoOn && !initialConfig.hasAnyLock()) {
            var changedTv = false
            if (!initialConfig.usePanelMode && initialConfig.sshHost.isBlank()) {
                initialConfig = initialConfig.copy(usePanelMode = true, autoStartOnBoot = true)
                changedTv = true
            } else if (!initialConfig.autoStartOnBoot) {
                initialConfig = initialConfig.copy(autoStartOnBoot = true)
                changedTv = true
            }
            if (initialConfig.usePanelMode &&
                initialConfig.selectedPanelServerId.isBlank() &&
                panelData.servers.isNotEmpty()
            ) {
                initialConfig = buildConfigFromPanelServer(panelData.servers.first(), initialConfig)
                changedTv = true
            }
            if (changedTv) ConfigStore.saveConfig(this, initialConfig)
        }

        applyConfigToUi(initialConfig)
        applyTvModeUi(focusDefaultOnEnable = tvAutoOn)

        subscribeVpnFlows()
        handleIncomingIntent(intent)

        PanelUiHelper.checkAndShowUpdateDialog(this, panelData.appUpdate)
        if (!hasMandatoryUpdate()) {
            PanelUiHelper.showUnreadNoticesIfAny(this, panelData.notices)
            checkZteOrMotorolaPrivateDnsOnce()
        }

        if (tvAutoOn) {
            triggerAutoConnectForTvIfReady(askVpnPermissionIfNeeded = false)
        }

        refreshPanelDataFromNetwork(silent = true, forceUiRefresh = false)
    }

    override fun onStart() {
        super.onStart()
        VpnStateBus.setUiVisible(this, true)
        VpnStateBus.syncFromDisk(this, onlyLogs = false)
        binding.mainCyberBg.setAnimationRunning(true)
        binding.drawerCyberBg.setAnimationRunning(binding.drawerLayout.isDrawerOpen(GravityCompat.START))
        ContextCompat.registerReceiver(
            this,
            ipcReceiver,
            IntentFilter(VpnStateBus.ACTION_IPC_UPDATE),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        val reconciled = reconcileConfigWithTunnel(ConfigStore.loadConfig(this))
        if (reconciled != activeConfig) {
            applyConfigToUi(reconciled)
        }

        refreshPanelDataFromNetwork(silent = true, forceUiRefresh = false)
    }

    override fun onStop() {
        VpnStateBus.setUiVisible(this, false)
        binding.mainCyberBg.setAnimationRunning(false)
        binding.drawerCyberBg.setAnimationRunning(false)
        try {
            unregisterReceiver(ipcReceiver)
        } catch (_: Exception) {
        }
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        updateDeviceOptimizerButtonLabel()
        applyTvModeUi(focusDefaultOnEnable = false)
    }

    override fun onDestroy() {
        stopRefreshButtonAnimation()
        TvModeHelper.detachWindowFocusHighlighter(window, tvFocusListener)
        tvFocusListener = null
        bannerBinding.webBannerPage.stopLoading()
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            if (binding.drawerLayout.isDrawerOpen(GravityCompat.START)) {
                binding.drawerLayout.closeDrawer(GravityCompat.START)
            } else {
                binding.drawerLayout.openDrawer(GravityCompat.START)
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun checkZteOrMotorolaPrivateDnsOnce() {
        if (hasMandatoryUpdate() || ConfigStore.hasPromptedZteMotoDns(this)) return
        val profile = BatteryAndSystemHelper.detectDeviceProfile(this)
        if (!profile.isZteOrMotorola) return
        if (profile.privateDns.isDisabled) {
            ConfigStore.markPromptedZteMotoDns(this)
            return
        }
        ConfigStore.markPromptedZteMotoDns(this)
        SaveAndDialogsHelper.showZteMotorolaDnsDialog(this)
    }

    private fun initTvNavigationHooks() {
        binding.drawerLayout.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerSlide(drawerView: View, slideOffset: Float) {
                if (slideOffset > 0.02f) {
                    binding.drawerCyberBg.setAnimationRunning(true)
                }
            }

            override fun onDrawerOpened(drawerView: View) {
                binding.drawerCyberBg.setAnimationRunning(true)
                if (ConfigStore.isTvModeEnabled(this@MainActivity)) {
                    binding.btnDrawerStore.post { binding.btnDrawerStore.requestFocus() }
                }
            }

            override fun onDrawerClosed(drawerView: View) {
                binding.drawerCyberBg.setAnimationRunning(false)
                if (ConfigStore.isTvModeEnabled(this@MainActivity)) {
                    binding.btnConnectToggle.post { binding.btnConnectToggle.requestFocus() }
                }
            }
        })

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.drawerLayout.isDrawerOpen(GravityCompat.START)) {
                    binding.drawerLayout.closeDrawer(GravityCompat.START)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })
    }

    private fun triggerAutoConnectForTvIfReady(askVpnPermissionIfNeeded: Boolean) {
        if (!ConfigStore.isTvModeEnabled(this)) return
        if (userDisconnectedManually || isVpnActiveNow() || hasMandatoryUpdate()) return

        var cfg = collectConfigFromUi()
        if (cfg.usePanelMode && cfg.selectedPanelServerId.isBlank() && panelData.servers.isNotEmpty()) {
            cfg = buildConfigFromPanelServer(panelData.servers.first(), cfg)
            ConfigStore.saveConfig(this, cfg)
            applyConfigToUi(cfg)
        }

        if (cfg.sshHost.isBlank()) return
        if (VpnService.prepare(this) == null || askVpnPermissionIfNeeded) {
            startConnectionFlow(allowBatteryPrompt = false)
        }
    }

    private fun applyTvModeUi(focusDefaultOnEnable: Boolean = false) {
        val tvOn = ConfigStore.isTvModeEnabled(this)
        binding.btnDrawerTvMode.text = if (tvOn) {
            "Modo TV (Control Remoto): Activado"
        } else {
            "Modo TV (Control Remoto): Apagado"
        }
        binding.tvModeGuideBar.visibility = if (tvOn) View.VISIBLE else View.GONE

        TvModeHelper.prepareInteractiveHierarchy(binding.root, tvOn)
        TvModeHelper.prepareInteractiveHierarchy(connBinding.root, tvOn)
        TvModeHelper.prepareInteractiveHierarchy(payloadBinding.root, tvOn)
        TvModeHelper.prepareInteractiveHierarchy(logsBinding.root, tvOn)
        TvModeHelper.prepareInteractiveHierarchy(binding.tabLayout, tvOn)

        if (tvOn != tabOrderTvMode) {
            updateFileBannerTab(lastBannerContent)
        }

        if (tvOn) {
            if (tvFocusListener == null) {
                tvFocusListener = TvModeHelper.attachWindowFocusHighlighter(
                    window = window,
                    context = this,
                    isEnabledProvider = { ConfigStore.isTvModeEnabled(this) }
                ) { _, label ->
                    binding.tvModeFocusedLabel.text = "Marcado: $label"
                }
            }
            if (focusDefaultOnEnable) {
                binding.root.post {
                    val firstServer = connBinding.llPanelServersList.getChildAt(0)
                    if (connBinding.cardPanelServers.visibility == View.VISIBLE && firstServer != null) {
                        firstServer.requestFocus()
                    } else {
                        binding.btnConnectToggle.requestFocus()
                    }
                }
            }
        } else {
            TvModeHelper.clearAllHighlights(binding.root)
        }
    }

    private fun showAlertTvReady(builder: MaterialAlertDialogBuilder) {
        val dialog = builder.create()
        dialog.show()
        TvModeHelper.enhanceDialog(this, dialog)
    }

    private fun hasMandatoryUpdate(): Boolean {
        val upd = panelData.appUpdate ?: return false
        return upd.mandatory && upd.versionCode > BuildConfig.VERSION_CODE && upd.downloadUrl.isNotBlank()
    }

    private fun updateDeviceOptimizerButtonLabel() {
        val profile = BatteryAndSystemHelper.detectDeviceProfile(this)
        val shortLabel = BatteryAndSystemHelper.getShortBrandLabel(this)
        binding.btnDrawerBattery.text = if (!profile.needsAttention) {
            "Optimizado ($shortLabel)"
        } else {
            "Optimizar ($shortLabel)"
        }
    }

    private fun applySavedTheme() {
        val chosen = PanelRepository.resolveTheme(panelData, ConfigStore.loadActiveThemeId(this))
        binding.mainCyberBg.applyTheme(chosen)
        binding.drawerCyberBg.applyTheme(chosen)
        applyThemeChromeAccents(chosen)
    }

    private fun applyThemeChromeAccents(theme: PanelTheme) {
        val density = resources.displayMetrics.density
        val defaultCyan = ContextCompat.getColor(this, R.color.accent_cyan)
        val defaultGreen = ContextCompat.getColor(this, R.color.accent_green)
        val txtSec = ContextCompat.getColor(this, R.color.text_secondary)

        val primary = safeColor(theme.accentPrimary, defaultCyan)
        val secondary = safeColor(theme.accentSecondary, defaultGreen)
        activePrimaryColor = primary
        activeSecondaryColor = secondary

        binding.tvAppSubtitle.setTextColor(primary)
        binding.tabLayout.setSelectedTabIndicatorColor(primary)
        binding.tabLayout.setTabTextColors(txtSec, primary)

        binding.cardMainStatus.background = GradientDrawable().apply {
            cornerRadius = 22f * density
            setColor(Color.argb(195, 10, 18, 36))
            setStroke((1.3f * density).toInt(), withAlpha(primary, 130))
        }

        binding.drawerLogoFrame.background = GradientDrawable().apply {
            cornerRadius = 22f * density
            setColor(Color.parseColor("#020612"))
            setStroke((1.8f * density).toInt(), primary)
        }

        binding.tvDrawerCreator.setTextColor(primary)
        binding.tvDrawerHwid.setTextColor(secondary)
        binding.btnDrawerCopyHwid.setTextColor(primary)
        binding.btnDrawerCopyHwid.iconTint = ColorStateList.valueOf(primary)
        binding.btnDrawerCopyHwid.strokeColor = ColorStateList.valueOf(withAlpha(primary, 90))

        val subtleStroke = ColorStateList.valueOf(withAlpha(primary, 80))
        listOf(
            binding.btnDrawerStore,
            binding.btnDrawerThemes,
            binding.btnDrawerNotices,
            binding.btnDrawerHostChecker,
            binding.btnDrawerTvMode,
            binding.btnDrawerGamingMode,
            binding.btnDrawerWifiShare,
            binding.btnDrawerSettings,
            binding.btnDrawerExcludedApps,
            binding.btnDrawerSaveEncrypted,
            binding.btnDrawerImport,
            binding.btnDrawerBattery,
            binding.btnDrawerUsageNotice
        ).forEach { btn ->
            btn.strokeColor = subtleStroke
        }

        connBinding.ivSectionServersIcon.imageTintList = ColorStateList.valueOf(primary)
        connBinding.tvSectionServersTitle.setTextColor(primary)
        connBinding.ivRefreshIcon.imageTintList = ColorStateList.valueOf(secondary)
        connBinding.tvRefreshText.setTextColor(secondary)
        connBinding.btnRefreshPanelServers.background = GradientDrawable().apply {
            cornerRadius = 50f * density
            setColor(Color.parseColor("#B30A1120"))
            setStroke((1.1f * density).toInt(), withAlpha(secondary, 125))
        }
        connBinding.btnRedeemServerCode.backgroundTintList = ColorStateList.valueOf(secondary)
        connBinding.btnRedeemServerCode.setTextColor(ContextCompat.getColor(this, R.color.bg_primary))

        connBinding.ivSectionSshIcon.imageTintList = ColorStateList.valueOf(primary)
        connBinding.tvSectionSshTitle.setTextColor(primary)
        connBinding.ivSectionSslIcon.imageTintList = ColorStateList.valueOf(primary)
        connBinding.tvSectionSslTitle.setTextColor(primary)
        connBinding.btnServerGuide.setTextColor(primary)
        connBinding.btnServerGuide.iconTint = ColorStateList.valueOf(primary)
        connBinding.btnServerGuide.strokeColor = subtleStroke

        payloadBinding.ivPayloadMethodsIcon.imageTintList = ColorStateList.valueOf(primary)
        payloadBinding.tvPayloadMethodsTitle.setTextColor(primary)
        payloadBinding.btnManagePayloadMethods.setTextColor(secondary)
        payloadBinding.btnManagePayloadMethods.iconTint = ColorStateList.valueOf(secondary)
        payloadBinding.btnManagePayloadMethods.strokeColor = ColorStateList.valueOf(withAlpha(secondary, 100))

        drawState(VpnStateBus.state.value, VpnStateBus.statusMessage.value)
    }

    private fun safeColor(raw: String, fallback: Int): Int {
        val t = raw.trim()
        if (t.isEmpty()) return fallback
        val hex = if (t.startsWith("#")) t else "#$t"
        return try {
            Color.parseColor(hex)
        } catch (_: Exception) {
            fallback
        }
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
    }

    private fun reconcileConfigWithTunnel(base: VpnConfig): VpnConfig {
        val running = VpnStateBus.state.value.isActiveTunnel()
        val runningServerId = VpnStateBus.connectedServerId.value.trim()

        var resolved = base
        if (running && runningServerId.isNotBlank() && resolved.selectedPanelServerId != runningServerId) {
            val matched = panelData.servers.firstOrNull { it.id == runningServerId }
            if (matched != null) {
                resolved = buildConfigFromPanelServer(matched, resolved)
                ConfigStore.saveConfig(this, resolved)
            }
        } else if (resolved.usePanelMode && resolved.selectedPanelServerId.isNotBlank()) {
            val matched = panelData.servers.firstOrNull { it.id == resolved.selectedPanelServerId }
            if (matched != null) {
                val updated = buildConfigFromPanelServer(matched, resolved)
                if (updated != resolved) {
                    resolved = updated
                    ConfigStore.saveConfig(this, resolved)
                }
            }
        }
        return resolved
    }

    private fun buildConfigFromPanelServer(item: PanelServerItem, base: VpnConfig): VpnConfig {
        val effectiveCreator = item.creatorTag
            .ifBlank { panelData.creatorTag }
            .ifBlank { base.creatorTag }
        return item.toVpnConfig(base).copy(
            usePanelMode = true,
            selectedPanelServerId = item.id,
            useHwidWhenEmpty = true,
            autoStartOnBoot = base.autoStartOnBoot || ConfigStore.isTvModeEnabled(this),
            creatorTag = effectiveCreator
        )
    }

    private fun startRefreshButtonAnimation() {
        isManualRefreshAnimating = true
        connBinding.btnRefreshPanelServers.isEnabled = false
        connBinding.tvRefreshText.text = "Actualizando..."
        refreshIconAnimator?.cancel()
        refreshIconAnimator = ObjectAnimator.ofFloat(connBinding.ivRefreshIcon, View.ROTATION, 0f, 360f).apply {
            duration = 750L
            repeatCount = ObjectAnimator.INFINITE
            interpolator = LinearInterpolator()
            start()
        }
    }

    private fun stopRefreshButtonAnimation() {
        if (!isManualRefreshAnimating && refreshIconAnimator == null) return
        isManualRefreshAnimating = false
        refreshIconAnimator?.cancel()
        refreshIconAnimator = null
        connBinding.ivRefreshIcon.rotation = 0f
        connBinding.tvRefreshText.text = "Actualizar"
        connBinding.btnRefreshPanelServers.isEnabled = true
    }

    private fun redeemShortCode() {
        val rawCode = connBinding.etShortServerCode.text?.toString()?.trim().orEmpty()
        if (rawCode.isEmpty()) {
            showMsg("Ingresa el código corto de tu servidor")
            return
        }

        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(connBinding.etShortServerCode.windowToken, 0)
        } catch (_: Exception) {
        }

        connBinding.btnRedeemServerCode.isEnabled = false
        connBinding.btnRedeemServerCode.text = "..."

        lifecycleScope.launch {
            try {
                val current = collectConfigFromUi()
                val res = withContext(Dispatchers.IO) {
                    PanelRepository.redeemServerByCode(this@MainActivity, rawCode, current)
                }
                when (res) {
                    is PanelRepository.CodeRedeemResult.Failure -> {
                        showAlertTvReady(
                            MaterialAlertDialogBuilder(this@MainActivity)
                                .setTitle("Código de servidor")
                                .setMessage(res.message)
                                .setPositiveButton("Entendido", null)
                        )
                    }
                    is PanelRepository.CodeRedeemResult.Success -> {
                        res.latestPanel?.let { panelData = it }
                        connBinding.etShortServerCode.setText("")
                        userDisconnectedManually = false

                        val custom = res.customConfig
                        if (custom != null) {
                            ConfigStore.saveConfig(this@MainActivity, custom)
                            applyConfigToUi(custom)
                            if (isVpnActiveNow()) {
                                sendSwitchServerToService(custom)
                                showMsg("✅ Código canjeado: conectando a '${res.server.name}'")
                            } else {
                                showMsg("✅ Servidor '${res.server.name}' importado por código")
                            }
                        } else {
                            onPanelServerClicked(res.server)
                        }
                    }
                }
            } finally {
                connBinding.btnRedeemServerCode.isEnabled = true
                connBinding.btnRedeemServerCode.text = "Importar"
            }
        }
    }

    private fun refreshPanelDataFromNetwork(silent: Boolean, forceUiRefresh: Boolean) {
        if (isSyncInProgress) {
            if (silent) return
            if (!activeSyncIsSilent) return
            activeSyncJob?.cancel()
        }

        val myToken = ++syncTokenCounter
        activeSyncToken = myToken
        isSyncInProgress = true
        activeSyncIsSilent = silent
        val minSpinUntilMs = if (!silent) System.currentTimeMillis() + 650L else 0L
        if (!silent) {
            startRefreshButtonAnimation()
        }

        activeSyncJob = lifecycleScope.launch {
            try {
                val sync = withContext(Dispatchers.IO) {
                    PanelRepository.syncFromPanelLive(this@MainActivity)
                }

                if (!silent) {
                    val remaining = minSpinUntilMs - System.currentTimeMillis()
                    if (remaining > 0L) delay(remaining)
                }

                if (sync == null) {
                    if (!silent) {
                        showMsg("No se pudo actualizar en este momento. Verifica tu conexión.")
                    }
                    return@launch
                }

                val fresh = sync.response
                val anythingChanged = sync.changed || forceUiRefresh || panelData.servers.size != fresh.servers.size
                panelData = fresh

                if (anythingChanged) {
                    PanelRepository.applyPanelDefaultThemeIfNew(this@MainActivity, fresh)
                    applySavedTheme()
                    PanelNotificationHelper.dispatchSystemNoticesIfNeeded(this@MainActivity, fresh.notices)

                    val current = if (activeConfig.usePanelMode) activeConfig else collectConfigFromUi()
                    if (current.usePanelMode) {
                        var updatedCfg = current
                        val matched = fresh.servers.firstOrNull { it.id == current.selectedPanelServerId }
                        if (matched != null) {
                            updatedCfg = buildConfigFromPanelServer(matched, current)
                        } else if (ConfigStore.isTvModeEnabled(this@MainActivity) &&
                            current.selectedPanelServerId.isBlank() &&
                            fresh.servers.isNotEmpty()
                        ) {
                            updatedCfg = buildConfigFromPanelServer(fresh.servers.first(), current)
                        }

                        val tunnelChanged = needsTunnelRestart(current, updatedCfg)
                        if (updatedCfg != current) {
                            ConfigStore.saveConfig(this@MainActivity, updatedCfg)
                            applyConfigToUi(updatedCfg)
                            if (tunnelChanged && isVpnActiveNow()) {
                                sendSwitchServerToService(updatedCfg)
                            }
                        } else {
                            applyConfigToUi(current)
                        }
                    } else {
                        binding.btnDrawerNotices.text = if (fresh.notices.isNotEmpty()) {
                            "Avisos del Panel (${fresh.notices.size})"
                        } else {
                            "Avisos del Panel"
                        }
                        binding.tvDrawerCreator.text = activeConfig.creatorTag
                            .ifBlank { fresh.creatorTag }
                            .ifBlank { "by: Yoni Gómez" }
                    }

                    if (ConfigStore.isTvModeEnabled(this@MainActivity)) {
                        triggerAutoConnectForTvIfReady(askVpnPermissionIfNeeded = false)
                    }

                    PanelUiHelper.checkAndShowUpdateDialog(this@MainActivity, fresh.appUpdate)
                    if (!hasMandatoryUpdate()) {
                        PanelUiHelper.showUnreadNoticesIfAny(this@MainActivity, fresh.notices)
                    }
                } else {
                    PanelNotificationHelper.dispatchSystemNoticesIfNeeded(this@MainActivity, fresh.notices)
                }

                if (!silent) {
                    showMsg("Actualizado (${fresh.servers.size} servidores disponibles)")
                }
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                if (myToken == activeSyncToken) {
                    isSyncInProgress = false
                    if (!silent) {
                        stopRefreshButtonAnimation()
                    }
                }
            }
        }
    }

    private fun needsTunnelRestart(oldCfg: VpnConfig, newCfg: VpnConfig): Boolean {
        return oldCfg.sshHost != newCfg.sshHost ||
            oldCfg.sshPort != newCfg.sshPort ||
            oldCfg.proxyHost != newCfg.proxyHost ||
            oldCfg.proxyPort != newCfg.proxyPort ||
            oldCfg.useTls != newCfg.useTls ||
            oldCfg.sniHost != newCfg.sniHost ||
            oldCfg.payload != newCfg.payload ||
            oldCfg.fallbackMethods != newCfg.fallbackMethods ||
            oldCfg.udpgwPort != newCfg.udpgwPort ||
            oldCfg.forceHwidAuth != newCfg.forceHwidAuth ||
            oldCfg.mobileDataOnly != newCfg.mobileDataOnly ||
            oldCfg.blockRoot != newCfg.blockRoot ||
            oldCfg.expiryDateMillis != newCfg.expiryDateMillis
    }

    private fun isVpnActiveNow(): Boolean {
        return VpnStateBus.state.value.isActiveTunnel()
    }

    private fun openHostChecker() {
        val current = collectConfigFromUi()
        val intent = Intent(this, HostCheckerActivity::class.java).apply {
            putExtra(HostCheckerActivity.EXTRA_CAN_EDIT_SERVER, !current.lockServerAndProxy && !current.usePanelMode)
            putExtra(HostCheckerActivity.EXTRA_CAN_EDIT_PROXY, (!current.lockServerAndProxy || current.unlockProxy) && !current.usePanelMode)
            putExtra(HostCheckerActivity.EXTRA_CAN_EDIT_PAYLOAD, !current.lockPayload && !current.usePanelMode)
        }
        hostCheckerLauncher.launch(intent)
    }

    private fun openSmartRenewalDialog(customTitle: String? = null, customMessage: String? = null) {
        val state = VpnStateBus.state.value
        val statusMsg = VpnStateBus.statusMessage.value
        val title = customTitle ?: when {
            state == VpnState.AUTH_ERROR -> "Renovar / Activar Acceso"
            activeConfig.expiryDateMillis > 0L && System.currentTimeMillis() > activeConfig.expiryDateMillis ->
                "Tu acceso venció"
            else -> "Tu acceso está por vencer"
        }
        val body = customMessage ?: when {
            state == VpnState.AUTH_ERROR ->
                "$statusMsg\n\nToca 'Renovar por WhatsApp' o 'Abrir Tienda' para activar o renovar tu acceso en segundos."
            activeConfig.expiryDateMillis > 0L -> {
                val fmt = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
                "Fecha de vencimiento: ${fmt.format(Date(activeConfig.expiryDateMillis))}.\n\nPuedes renovar ahora mismo con 1 toque sin perder tu servicio."
            }
            else -> "Renueva o activa tu acceso con 1 toque."
        }

        PanelUiHelper.showSmartRenewalDialog(
            context = this,
            title = title,
            message = body,
            myHwid = myHwid,
            storeUrl = panelData.storeUrl,
            onFallbackWhatsApp = { launchWhatsApp() }
        )
    }

    private fun handleIncomingIntent(incoming: Intent?) {
        if (incoming?.getBooleanExtra(PanelNotificationHelper.EXTRA_OPEN_NOTICES, false) == true) {
            incoming.removeExtra(PanelNotificationHelper.EXTRA_OPEN_NOTICES)
            PanelUiHelper.showNoticesListDialog(this, "Avisos del Panel", panelData.notices)
            return
        }

        val action = incoming?.action ?: return
        val uri: Uri? = when (action) {
            Intent.ACTION_VIEW -> incoming.data
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(incoming, Intent.EXTRA_STREAM, Uri::class.java)
            else -> null
        }
        if (uri == null) return
        incoming.action = null
        incoming.data = null
        importFromUriCheckingState(uri)
    }

    private fun importFromUriCheckingState(uri: Uri) {
        val raw = try {
            contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
        } catch (e: Exception) {
            showMsg("No se pudo abrir el archivo: ${e.message}")
            return
        }

        val trimmed = raw.trim()
        if (!trimmed.startsWith("HCYONI2:") && !trimmed.startsWith("{")) {
            showMsg("Este archivo no es una configuración válida de HC YONI")
            return
        }

        VpnStateBus.syncFromDisk(this, onlyLogs = false)
        if (isVpnActiveNow()) {
            showAlertTvReady(
                MaterialAlertDialogBuilder(this)
                    .setTitle("VPN actualmente conectada")
                    .setMessage("La VPN está encendida. ¿Deseas desconectarla para importar este nuevo servidor?")
                    .setPositiveButton("Desconectar e importar") { _, _ ->
                        startService(Intent(this, HcYoniVpnService::class.java).apply {
                            action = HcYoniVpnService.ACTION_DISCONNECT
                        })
                        proceedImportContent(raw)
                    }
                    .setNegativeButton("Cancelar", null)
            )
        } else {
            proceedImportContent(raw)
        }
    }

    private fun proceedImportContent(raw: String) {
        if (SecurityAndDeviceHelper.requiresPassword(raw)) {
            SaveAndDialogsHelper.showImportPasswordPrompt(this) { pass ->
                processImportedRaw(raw, pass)
            }
        } else {
            processImportedRaw(raw, "")
        }
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.drawerScroll) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, 0, bars.bottom)
            insets
        }
    }

    private fun buildTabList(includeBanner: Boolean): List<TabPageItem> {
        val list = mutableListOf<TabPageItem>()
        val tvOn = ConfigStore.isTvModeEnabled(this)
        if (tvOn) {
            list.add(TabPageItem(ID_CONN, "Conexión", connBinding.root))
            if (includeBanner) {
                list.add(TabPageItem(ID_BANNER, "Banner", bannerBinding.root))
            }
        } else {
            if (includeBanner) {
                list.add(TabPageItem(ID_BANNER, "Banner", bannerBinding.root))
            }
            list.add(TabPageItem(ID_CONN, "Conexión", connBinding.root))
        }
        list.add(TabPageItem(ID_PAYLOAD, "Payload", payloadBinding.root))
        list.add(TabPageItem(ID_LOGS, "Registro", logsBinding.root))
        return list
    }

    private fun initSwipePages() {
        showingBannerTab = false
        tabOrderTvMode = ConfigStore.isTvModeEnabled(this)
        tabPages = buildTabList(includeBanner = false)

        val adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            init {
                setHasStableIds(true)
            }

            override fun getItemCount(): Int = tabPages.size
            override fun getItemId(position: Int): Long = tabPages[position].id

            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val container = FrameLayout(parent.context).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
                return object : RecyclerView.ViewHolder(container) {}
            }

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val container = holder.itemView as FrameLayout
                val page = tabPages[position].view
                if (page.parent !== container) {
                    (page.parent as? ViewGroup)?.removeView(page)
                    container.removeAllViews()
                    container.addView(
                        page,
                        FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT
                        )
                    )
                }
                page.post { page.requestLayout() }
                TvModeHelper.prepareInteractiveHierarchy(page, ConfigStore.isTvModeEnabled(this@MainActivity))
            }
        }

        pagerAdapter = adapter
        binding.viewPager.adapter = adapter
        binding.viewPager.offscreenPageLimit = 3
        TabLayoutMediator(binding.tabLayout, binding.viewPager) { tab, pos ->
            tab.text = tabPages.getOrNull(pos)?.title.orEmpty()
        }.attach()
        binding.tabLayout.post {
            TvModeHelper.prepareInteractiveHierarchy(binding.tabLayout, ConfigStore.isTvModeEnabled(this))
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun initPanelServersTouchAndSearch() {
        var downX = 0f
        var downY = 0f
        connBinding.scrollPanelServers.setOnTouchListener { v, event ->
            val canScroll = v.canScrollVertically(-1) || v.canScrollVertically(1)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    if (canScroll) {
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = abs(event.x - downX)
                    val dy = abs(event.y - downY)
                    if (dx > dy * 1.35f && dx > 24f) {
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                    } else if (canScroll) {
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            false
        }

        connBinding.hsvServerCategories.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    if (v.canScrollHorizontally(-1) || v.canScrollHorizontally(1)) {
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            false
        }

        connBinding.etSearchPanelServers.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val query = s?.toString()?.trim().orEmpty()
                connBinding.btnClearServerSearch.visibility = if (query.isEmpty()) View.GONE else View.VISIBLE
                if (query != serverSearchQuery) {
                    serverSearchQuery = query
                    renderPanelServersSection(activeConfig, resetScroll = true)
                }
            }
        })

        connBinding.btnClearServerSearch.setOnClickListener {
            connBinding.etSearchPanelServers.setText("")
        }
    }

    private fun renderPanelServersSection(config: VpnConfig, resetScroll: Boolean) {
        val allServers = panelData.servers
        connBinding.boxShortCodeImport.visibility = View.VISIBLE

        if (allServers.isEmpty()) {
            connBinding.boxSearchPanelServers.visibility = View.GONE
            connBinding.hsvServerCategories.visibility = View.GONE
            connBinding.scrollPanelServers.visibility = View.GONE
            connBinding.tvPanelServersEmpty.visibility = View.VISIBLE
            connBinding.tvPanelServersEmpty.text = "No hay servidores públicos todavía. Usa un Código Corto arriba o toca Actualizar."
            connBinding.tvSelectedPanelServer.text = "Sin servidores públicos por el momento"
            return
        }

        connBinding.boxSearchPanelServers.visibility = View.VISIBLE
        val categories = panelData.resolvedCategories()
        val matchedCategory = categories.firstOrNull { it.equals(selectedServerCategory, ignoreCase = true) }
        selectedServerCategory = matchedCategory ?: "Todos"

        connBinding.hsvServerCategories.visibility = View.VISIBLE
        renderServerCategoryChips(categories)

        val categoryFiltered = if (selectedServerCategory.equals("Todos", ignoreCase = true)) {
            allServers
        } else {
            allServers.filter { it.effectiveCategory().equals(selectedServerCategory, ignoreCase = true) }
        }

        val queryLower = serverSearchQuery.lowercase(Locale.getDefault())
        val filteredServers = if (queryLower.isEmpty()) {
            categoryFiltered
        } else {
            categoryFiltered.filter { srv ->
                srv.name.lowercase(Locale.getDefault()).contains(queryLower) ||
                    srv.description.lowercase(Locale.getDefault()).contains(queryLower) ||
                    srv.effectiveCategory().lowercase(Locale.getDefault()).contains(queryLower) ||
                    srv.shortCode.lowercase(Locale.getDefault()).contains(queryLower)
            }
        }

        val activeMatched = allServers.firstOrNull { it.id == config.selectedPanelServerId }
        connBinding.tvSelectedPanelServer.text = if (activeMatched != null) {
            val methodsTag = if (activeMatched.totalMethodsCount() > 1) {
                " • ${activeMatched.totalMethodsCount()} métodos"
            } else {
                ""
            }
            "Activo: ${activeMatched.name} (${activeMatched.effectiveCategory()}$methodsTag)"
        } else {
            "Toca un servidor de la lista para conectarte"
        }

        if (filteredServers.isEmpty()) {
            connBinding.scrollPanelServers.visibility = View.GONE
            connBinding.tvPanelServersEmpty.visibility = View.VISIBLE
            connBinding.tvPanelServersEmpty.text = if (queryLower.isNotEmpty()) {
                "No se encontró '$serverSearchQuery' en '$selectedServerCategory'."
            } else {
                "No hay servidores en '$selectedServerCategory'. Toca Actualizar o cambia de categoría."
            }
            return
        }

        connBinding.scrollPanelServers.visibility = View.VISIBLE
        connBinding.tvPanelServersEmpty.visibility = View.GONE

        PanelUiHelper.populateServerList(
            context = this,
            container = connBinding.llPanelServersList,
            servers = filteredServers,
            selectedId = config.selectedPanelServerId
        ) { chosen -> onPanelServerClicked(chosen) }

        adjustPanelServersScrollHeight(filteredServers.size)
        if (resetScroll) {
            connBinding.scrollPanelServers.post {
                connBinding.scrollPanelServers.scrollTo(0, 0)
            }
        }
        TvModeHelper.prepareInteractiveHierarchy(
            connBinding.llPanelServersList,
            ConfigStore.isTvModeEnabled(this)
        )
    }

    private fun renderServerCategoryChips(categories: List<String>) {
        val container = connBinding.llServerCategories
        container.removeAllViews()

        val density = resources.displayMetrics.density
        val darkText = ContextCompat.getColor(this, R.color.bg_primary)
        val txtPrimary = ContextCompat.getColor(this, R.color.text_primary)
        val strokeColor = withAlpha(activePrimaryColor, 100)
        val tvOn = ConfigStore.isTvModeEnabled(this)

        for (cat in categories) {
            val isSelected = cat.equals(selectedServerCategory, ignoreCase = true)
            val pill = TextView(this).apply {
                text = cat
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                isFocusable = true
                isClickable = true
                contentDescription = "Categoría $cat"
                setTextColor(if (isSelected) darkText else txtPrimary)
                setPadding(
                    (14 * density).toInt(),
                    (7 * density).toInt(),
                    (14 * density).toInt(),
                    (7 * density).toInt()
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = (8 * density).toInt()
                }
                background = GradientDrawable().apply {
                    cornerRadius = 50f * density
                    setColor(if (isSelected) activePrimaryColor else Color.parseColor("#B30A1120"))
                    setStroke(
                        (1.2f * density).toInt(),
                        if (isSelected) activePrimaryColor else strokeColor
                    )
                }
                setOnClickListener {
                    if (!selectedServerCategory.equals(cat, ignoreCase = true)) {
                        selectedServerCategory = cat
                        renderPanelServersSection(activeConfig, resetScroll = true)
                    }
                }
            }
            container.addView(pill)
        }
        TvModeHelper.prepareInteractiveHierarchy(container, tvOn)
    }

    private fun adjustPanelServersScrollHeight(serverCount: Int) {
        val scroll = connBinding.scrollPanelServers
        val list = connBinding.llPanelServersList
        if (serverCount <= 3) {
            val lp = scroll.layoutParams
            if (lp.height != ViewGroup.LayoutParams.WRAP_CONTENT) {
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                scroll.layoutParams = lp
            }
            return
        }

        val density = resources.displayMetrics.density
        val fallbackMaxPx = (242 * density).toInt()
        if (scroll.layoutParams.height == ViewGroup.LayoutParams.WRAP_CONTENT) {
            scroll.layoutParams = scroll.layoutParams.apply { height = fallbackMaxPx }
        }

        list.post {
            if (list.childCount > 3) {
                val availWidth = scroll.width.takeIf { it > 0 }
                    ?: (resources.displayMetrics.widthPixels - (56 * density).toInt())
                val widthSpec = View.MeasureSpec.makeMeasureSpec(availWidth, View.MeasureSpec.AT_MOST)
                val zeroSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                var threeCardsHeight = 0
                for (i in 0 until 3) {
                    val child = list.getChildAt(i)
                    if (child.height <= 0) {
                        child.measure(widthSpec, zeroSpec)
                    }
                    val h = if (child.height > 0) child.height else child.measuredHeight
                    val margins = (child.layoutParams as? ViewGroup.MarginLayoutParams)?.let {
                        it.topMargin + it.bottomMargin
                    } ?: 0
                    threeCardsHeight += h + margins
                }
                val targetHeight = if (threeCardsHeight > 0) threeCardsHeight else fallbackMaxPx
                val lp = scroll.layoutParams
                if (lp.height != targetHeight) {
                    lp.height = targetHeight
                    scroll.layoutParams = lp
                }
            }
        }
    }

    private fun initPayloadControls() {
        val tags = listOf(
            "[crlf]", "[crlf*2]", "[host]", "[ssh_host]", "[host_port]",
            "[sni]", "[port]", "[split]", "[delay_split]", "[instant_split]",
            "[ua]", "[ws_key]", "[rotate=a;b]", "[netdata]", "[protocol]"
        )
        val bg = ContextCompat.getColor(this, R.color.bg_card)
        val stroke = ContextCompat.getColor(this, R.color.stroke_subtle)
        val cyan = ContextCompat.getColor(this, R.color.accent_cyan)

        tags.forEach { tag ->
            val chip = Chip(this).apply {
                text = tag
                isCheckable = false
                isFocusable = true
                setTextColor(cyan)
                chipBackgroundColor = ColorStateList.valueOf(bg)
                chipStrokeColor = ColorStateList.valueOf(stroke)
                chipStrokeWidth = resources.displayMetrics.density
                setOnClickListener {
                    if (activeConfig.lockPayload) return@setOnClickListener
                    val ed = payloadBinding.etPayload.text ?: return@setOnClickListener
                    val s = payloadBinding.etPayload.selectionStart.coerceAtLeast(0)
                    val e = payloadBinding.etPayload.selectionEnd.coerceAtLeast(0)
                    ed.replace(minOf(s, e), maxOf(s, e), tag)
                    payloadBinding.etPayload.requestFocus()
                }
            }
            payloadBinding.chipGroupTags.addView(chip)
        }

        payloadBinding.chipPresetWs.setOnClickListener {
            if (!activeConfig.lockPayload) {
                payloadBinding.etPayload.setText("GET / HTTP/1.1[crlf]Host: [host][crlf]Upgrade: websocket[crlf]Connection: Upgrade[crlf][crlf]")
            }
        }
        payloadBinding.chipPresetDirectSplit.setOnClickListener {
            if (!activeConfig.lockPayload) {
                payloadBinding.etPayload.setText("GET / HTTP/1.1[crlf]Host: [sni][crlf][crlf][split]GET / HTTP/1.1[crlf]Host: [host][crlf]Upgrade: websocket[crlf]Connection: Upgrade[crlf][crlf]")
            }
        }
        payloadBinding.chipPresetSslWs.setOnClickListener {
            if (!activeConfig.lockPayload) {
                if (!activeConfig.lockServerAndProxy) connBinding.switchUseTls.isChecked = true
                payloadBinding.etPayload.setText("GET wss://[host]/ HTTP/1.1[crlf]Host: [host][crlf]Upgrade: websocket[crlf]Connection: Upgrade[crlf][crlf]")
            }
        }
        payloadBinding.chipPresetProxyConnect.setOnClickListener {
            if (!activeConfig.lockPayload) {
                payloadBinding.etPayload.setText("CONNECT [host_port] HTTP/1.1[crlf]Host: [host_port][crlf]Proxy-Connection: Keep-Alive[crlf][crlf]")
            }
        }
    }

    private fun initHostAutoParser() {
        connBinding.etSshHost.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (activeConfig.lockServerAndProxy || activeConfig.usePanelMode) return
                val raw = s?.toString()?.trim().orEmpty()
                if (!raw.contains("@")) return
                val idx = raw.indexOf('@')
                val left = raw.substring(0, idx).trim()
                val right = raw.substring(idx + 1).trim()
                val hostParts = left.split(":")
                val host = hostParts[0].trim()
                val port = hostParts.getOrNull(1)?.trim()?.toIntOrNull()
                val credParts = right.split(":", limit = 2)
                if (host.isNotBlank()) {
                    connBinding.etSshHost.removeTextChangedListener(this)
                    connBinding.etSshHost.setText(host)
                    connBinding.etSshHost.setSelection(host.length)
                    connBinding.etSshHost.addTextChangedListener(this)
                    if (port != null && port in 1..65535) connBinding.etSshPort.setText(port.toString())
                    if (!activeConfig.lockCredentials && !activeConfig.forceHwidAuth) {
                        credParts.getOrNull(0)?.trim()?.takeIf { it.isNotEmpty() }?.let { connBinding.etUsername.setText(it) }
                        credParts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { connBinding.etPassword.setText(it) }
                    }
                    showMsg("Cuenta SSH separada automáticamente")
                }
            }
        })
    }

    private fun initClickEvents() {
        binding.tvDrawerHwid.text = myHwid
        binding.btnOpenDrawer.setOnClickListener { binding.drawerLayout.openDrawer(GravityCompat.START) }
        binding.btnImportConfig.setOnClickListener { importLauncher.launch(arrayOf("*/*")) }
        binding.btnExportConfig.setOnClickListener { openSaveDialog() }
        binding.btnClearConfig.setOnClickListener { askClearConfig() }

        binding.btnSmartRenew.setOnClickListener { openSmartRenewalDialog() }
        binding.tvExpiryBadge.setOnClickListener { openSmartRenewalDialog() }

        connBinding.btnModePanel.setOnClickListener {
            if (activeConfig.usePanelMode) return@setOnClickListener
            val updated = collectConfigFromUi().copy(usePanelMode = true)
            ConfigStore.saveConfig(this, updated)
            applyConfigToUi(updated)
            refreshPanelDataFromNetwork(silent = true, forceUiRefresh = true)
        }
        connBinding.btnModeManual.setOnClickListener {
            if (activeConfig.usePanelMode && activeConfig.selectedPanelServerId.isNotBlank()) {
                showAlertTvReady(
                    MaterialAlertDialogBuilder(this)
                        .setTitle("Host / IP Manual bloqueado")
                        .setMessage(
                            "Estás usando un servidor del Panel. El apartado Host / IP Manual permanece bloqueado hasta que borres la configuración del servidor actual."
                        )
                        .setPositiveButton("Entendido", null)
                        .setNeutralButton("Borrar configuración") { _, _ -> askClearConfig() }
                )
                return@setOnClickListener
            }
            val updated = collectConfigFromUi().copy(
                usePanelMode = false,
                selectedPanelServerId = ""
            )
            ConfigStore.saveConfig(this, updated)
            applyConfigToUi(updated)
        }
        connBinding.btnRefreshPanelServers.setOnClickListener {
            refreshPanelDataFromNetwork(silent = false, forceUiRefresh = true)
        }
        connBinding.btnRedeemServerCode.setOnClickListener {
            redeemShortCode()
        }
        connBinding.etShortServerCode.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                redeemShortCode()
                true
            } else {
                false
            }
        }
        connBinding.btnServerGuide.setOnClickListener {
            SaveAndDialogsHelper.showServersGuideDialog(this)
        }

        binding.btnDrawerCopyHwid.setOnClickListener {
            copyClipboard("HWID HC YONI", myHwid, "HWID copiado: $myHwid")
        }
        binding.btnDrawerStore.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            PanelUiHelper.showStoreDialog(this, panelData.storeUrl)
        }
        binding.btnDrawerThemes.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            PanelUiHelper.showThemePickerDialog(
                this,
                panelData,
                ConfigStore.loadActiveThemeId(this)
            ) { chosen ->
                ConfigStore.saveActiveThemeId(this, chosen.id, fromUser = true)
                applySavedTheme()
                applyConfigToUi(activeConfig)
                showMsg("Tema aplicado: ${chosen.name}")
            }
        }
        binding.btnDrawerNotices.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            PanelUiHelper.showNoticesListDialog(this, "Avisos del Panel", panelData.notices)
        }
        binding.btnDrawerHostChecker.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            openHostChecker()
        }
        binding.btnDrawerTvMode.setOnClickListener {
            val newTvState = !ConfigStore.isTvModeEnabled(this)
            ConfigStore.setTvModeEnabled(this, newTvState)
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            if (newTvState) {
                userDisconnectedManually = false
                var updated = collectConfigFromUi()
                if (!updated.hasAnyLock()) {
                    updated = updated.copy(usePanelMode = true, autoStartOnBoot = true)
                    if (updated.selectedPanelServerId.isBlank() && panelData.servers.isNotEmpty()) {
                        updated = buildConfigFromPanelServer(panelData.servers.first(), updated)
                    }
                } else {
                    updated = updated.copy(autoStartOnBoot = true)
                }
                ConfigStore.saveConfig(this, updated)
                applyConfigToUi(updated)
                applyTvModeUi(focusDefaultOnEnable = true)
                triggerAutoConnectForTvIfReady(askVpnPermissionIfNeeded = true)
                showMsg("Modo TV activado • Conectando automáticamente...")
            } else {
                applyTvModeUi(focusDefaultOnEnable = false)
                showMsg("Modo TV desactivado")
            }
        }
        binding.btnDrawerGamingMode.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            val current = collectConfigFromUi()
            SaveAndDialogsHelper.showGamingModeDialog(this, current) { gamingOn, gamingApps ->
                val updated = current.copy(gamingModeOnly = gamingOn, gamingAllowedApps = gamingApps)
                ConfigStore.saveConfig(this, updated)
                applyConfigToUi(updated)
                reapplyTunIfActive()
                showMsg(
                    if (gamingOn) "Modo Gaming activado (${gamingApps.size} app(s))"
                    else "Modo Gaming apagado (internet para todas las apps)"
                )
            }
        }
        binding.btnDrawerWifiShare.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            val current = collectConfigFromUi()
            SaveAndDialogsHelper.showWifiShareDialog(
                this,
                current,
                onCopyProxyAddr = { addr -> copyClipboard("Proxy Wi-Fi HC YONI", addr, "Copiado: $addr") },
                onSave = { enabled, port ->
                    val updated = current.copy(wifiShareEnabled = enabled, wifiSharePort = port)
                    ConfigStore.saveConfig(this, updated)
                    applyConfigToUi(updated)
                    val curState = VpnStateBus.state.value
                    if (curState == VpnState.CONNECTED || curState == VpnState.CONNECTED_NO_TRAFFIC) {
                        startService(
                            Intent(this, HcYoniVpnService::class.java).apply {
                                action = HcYoniVpnService.ACTION_REFRESH_WIFI_SHARE
                            }
                        )
                    }
                    showMsg(if (enabled) "Pasar Wi-Fi activado (puerto $port)" else "Pasar Wi-Fi apagado")
                }
            )
        }
        binding.btnDrawerSettings.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            val current = collectConfigFromUi()
            SaveAndDialogsHelper.showFullSettingsDialog(this, current) { updated ->
                var finalCfg = updated
                val tvOn = ConfigStore.isTvModeEnabled(this)
                if (tvOn && finalCfg.usePanelMode && finalCfg.selectedPanelServerId.isBlank() && panelData.servers.isNotEmpty()) {
                    finalCfg = buildConfigFromPanelServer(panelData.servers.first(), finalCfg)
                }
                ConfigStore.saveConfig(this, finalCfg)
                applyConfigToUi(finalCfg)
                applyTvModeUi(focusDefaultOnEnable = tvOn)
                if (tvOn) {
                    userDisconnectedManually = false
                    triggerAutoConnectForTvIfReady(askVpnPermissionIfNeeded = true)
                }
                showMsg("Ajustes guardados")
            }
        }
        binding.btnDrawerExcludedApps.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            SaveAndDialogsHelper.showExcludedAppsPicker(this, activeConfig.excludedApps) { chosen ->
                val updated = collectConfigFromUi().copy(excludedApps = chosen)
                ConfigStore.saveConfig(this, updated)
                applyConfigToUi(updated)
                reapplyTunIfActive()
                showMsg("Aplicaciones excluidas actualizadas (${chosen.size})")
            }
        }
        binding.btnDrawerSaveEncrypted.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            openSaveDialog()
        }
        binding.btnDrawerImport.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            importLauncher.launch(arrayOf("*/*"))
        }
        binding.btnDrawerBattery.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            SaveAndDialogsHelper.showBatteryProtectionDialog(this)
        }
        binding.btnDrawerUsageNotice.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            SaveAndDialogsHelper.showUsageCreditsDialog(this, myHwid) {
                copyClipboard("WhatsApp", "3873063499", "Número 3873063499 copiado")
            }
        }
        binding.btnDrawerContact.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            launchWhatsApp()
        }
        binding.btnDrawerClearConfig.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            askClearConfig()
        }

        connBinding.switchUseTls.setOnCheckedChangeListener { _, checked ->
            connBinding.tilSniHost.visibility = if (checked) View.VISIBLE else View.GONE
        }

        binding.btnConnectToggle.setOnClickListener {
            if (isVpnActiveNow()) {
                userDisconnectedManually = true
                startService(Intent(this, HcYoniVpnService::class.java).apply { action = HcYoniVpnService.ACTION_DISCONNECT })
            } else {
                userDisconnectedManually = false
                startConnectionFlow(allowBatteryPrompt = true)
            }
        }

        payloadBinding.btnClearPayload.setOnClickListener {
            if (!activeConfig.lockPayload) payloadBinding.etPayload.setText("")
        }
        payloadBinding.btnSaveConfig.setOnClickListener {
            val cfg = collectConfigFromUi()
            ConfigStore.saveConfig(this, cfg)
            applyConfigToUi(cfg)
            showMsg("Configuración guardada")
        }
        payloadBinding.btnManagePayloadMethods.setOnClickListener {
            if (activeConfig.usePanelMode || activeConfig.lockPayload || activeConfig.lockServerAndProxy) {
                showMsg("Los métodos de un servidor del Panel o protegido no se pueden modificar aquí")
                return@setOnClickListener
            }
            val current = collectConfigFromUi()
            SaveAndDialogsHelper.showBackupMethodsDialog(this, current) { updatedMethods ->
                val updated = current.copy(fallbackMethods = updatedMethods)
                ConfigStore.saveConfig(this, updated)
                applyConfigToUi(updated)
                showMsg("Métodos guardados (${updatedMethods.size} respaldo/s)")
            }
        }

        logsBinding.btnCopyLogs.setOnClickListener {
            copyClipboard("HC YONI Logs", logsBinding.tvLogs.text?.toString().orEmpty(), "Registro copiado")
        }
        logsBinding.btnClearLogs.setOnClickListener { VpnStateBus.clearLogs() }
    }

    private fun onPanelServerClicked(item: PanelServerItem) {
        val current = collectConfigFromUi()
        val updated = buildConfigFromPanelServer(item, current)
        val sameServer = item.id == activeConfig.selectedPanelServerId
        userDisconnectedManually = false

        ConfigStore.saveConfig(this, updated)
        applyConfigToUi(updated)

        if (isVpnActiveNow()) {
            if (!sameServer || needsTunnelRestart(activeConfig, updated)) {
                sendSwitchServerToService(updated)
                showMsg("Cambiando al instante a '${item.name}'...")
            } else {
                showMsg("Servidor '${item.name}' actualizado")
            }
        } else {
            showMsg("Servidor '${item.name}' seleccionado")
        }
    }

    private fun sendSwitchServerToService(updated: VpnConfig) {
        val intent = Intent(this, HcYoniVpnService::class.java).apply {
            action = HcYoniVpnService.ACTION_SWITCH_SERVER
            putExtra(HcYoniVpnService.EXTRA_CONFIG_JSON, updated.toJson(includeSecrets = true))
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun reapplyTunIfActive() {
        if (isVpnActiveNow()) {
            val cfg = collectConfigFromUi()
            ConfigStore.saveConfig(this, cfg)
            startService(
                Intent(this, HcYoniVpnService::class.java).apply {
                    action = HcYoniVpnService.ACTION_RECONNECT_TUN
                    putExtra(HcYoniVpnService.EXTRA_CONFIG_JSON, cfg.toJson(includeSecrets = true))
                }
            )
        }
    }

    private fun openSaveDialog() {
        val current = collectConfigFromUi()
        ConfigStore.saveConfig(this, current)
        SaveAndDialogsHelper.showEncryptedSaveDialog(this, current, myHwid) { filename, secured, pass ->
            pendingExportConfig = secured
            pendingExportPassword = pass
            try {
                val saved = SaveAndDialogsHelper.saveYoniToHcYoniFolder(this, filename, secured, pass)
                SaveAndDialogsHelper.showSavedSuccessDialog(this, saved) {
                    exportSafLauncher.launch(filename)
                }
            } catch (_: Exception) {
                exportSafLauncher.launch(filename)
            }
        }
    }

    private fun processImportedRaw(raw: String, pass: String) {
        try {
            val imported = SecurityAndDeviceHelper.decryptYoniConfig(raw, pass).copy(
                usePanelMode = false,
                selectedPanelServerId = "",
                useHwidWhenEmpty = true
            )
            ConfigStore.saveConfig(this, imported)
            applyConfigToUi(imported)
            if (imported.configNote.isBlank()) {
                switchToConnectionTab()
            }
            VpnStateBus.log("Config", "Archivo '${imported.profileName}' importado", LogLevel.SUCCESS)
            showMsg("Servidor '${imported.profileName}' importado")
        } catch (e: Exception) {
            showMsg("Error al abrir archivo: ${e.message}")
        }
    }

    private fun askClearConfig() {
        showAlertTvReady(
            MaterialAlertDialogBuilder(this)
                .setTitle("Borrar configuración actual")
                .setMessage("¿Deseas borrar el servidor, payload y candados actuales para empezar de cero?")
                .setPositiveButton("Sí, borrar") { _, _ ->
                    userDisconnectedManually = true
                    if (VpnStateBus.state.value.isActiveTunnel()) {
                        startService(Intent(this, HcYoniVpnService::class.java).apply { action = HcYoniVpnService.ACTION_DISCONNECT })
                    }
                    val blank = VpnConfig(
                        usePanelMode = activeConfig.usePanelMode || ConfigStore.isTvModeEnabled(this),
                        selectedPanelServerId = "",
                        useHwidWhenEmpty = true,
                        autoStartOnBoot = ConfigStore.isTvModeEnabled(this),
                        creatorTag = panelData.creatorTag
                    )
                    ConfigStore.saveConfig(this, blank)
                    applyConfigToUi(blank)
                    showMsg("Configuración borrada • Host / IP Manual desbloqueado")
                }
                .setNegativeButton("Cancelar", null)
        )
    }

    private fun switchToConnectionTab() {
        val idx = tabPages.indexOfFirst { it.id == ID_CONN }.coerceAtLeast(0)
        binding.viewPager.setCurrentItem(idx, true)
    }

    private fun switchToPayloadTab() {
        val idx = tabPages.indexOfFirst { it.id == ID_PAYLOAD }.coerceAtLeast(0)
        binding.viewPager.setCurrentItem(idx, true)
    }

    private fun startConnectionFlow(allowBatteryPrompt: Boolean = true) {
        val cfg = collectConfigFromUi().copy(useHwidWhenEmpty = true)
        if (cfg.sshHost.isBlank()) {
            showMsg(
                if (cfg.usePanelMode) "Selecciona un servidor del Panel primero"
                else "Ingresa el Host o IP del servidor SSH"
            )
            switchToConnectionTab()
            return
        }
        ConfigStore.saveConfig(this, cfg)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingBatteryPromptOnStart = allowBatteryPrompt
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        prepareAndStartVpn(allowBatteryPrompt = allowBatteryPrompt)
    }

    @SuppressLint("BatteryLife")
    private fun prepareAndStartVpn(allowBatteryPrompt: Boolean = true) {
        if (allowBatteryPrompt &&
            !ConfigStore.isTvModeEnabled(this) &&
            !ConfigStore.hasPromptedBatteryOnce(this) &&
            !BatteryAndSystemHelper.isIgnoringBatteryOptimizations(this)
        ) {
            ConfigStore.markPromptedBatteryOnce(this)
            val batIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            if (batIntent.resolveActivity(packageManager) != null) {
                try {
                    batteryOptLauncher.launch(batIntent)
                    return
                } catch (_: Throwable) {
                }
            }
        }
        launchVpnPermissionOrStart()
    }

    private fun launchVpnPermissionOrStart() {
        val intent = VpnService.prepare(this)
        if (intent != null) vpnPermLauncher.launch(intent) else startVpnService()
    }

    private fun startVpnService() {
        val cfg = ConfigStore.loadConfig(this)
        ContextCompat.startForegroundService(
            this,
            Intent(this, HcYoniVpnService::class.java).apply {
                action = HcYoniVpnService.ACTION_CONNECT
                putExtra(HcYoniVpnService.EXTRA_CONFIG_JSON, cfg.toJson(includeSecrets = true))
            }
        )
    }

    private fun applyConfigToUi(config: VpnConfig) {
        activeConfig = config
        binding.tvDrawerCreator.text = config.creatorTag
            .ifBlank { panelData.creatorTag }
            .ifBlank { "by: Yoni Gómez" }
        binding.tvLockedBadge.visibility = if (config.hasAnyLock()) View.VISIBLE else View.GONE

        val hasAnyCredOrSrvLock = config.lockServerAndProxy || config.lockCredentials || config.forceHwidAuth
        connBinding.tvLockNoticeSsh.visibility = if (hasAnyCredOrSrvLock) View.VISIBLE else View.GONE
        if (hasAnyCredOrSrvLock) {
            connBinding.tvLockNoticeSsh.text = when {
                config.forceHwidAuth -> "Servidor protegido • Conexión por HWID"
                config.lockServerAndProxy && !config.lockCredentials ->
                    "Servidor y payload protegidos • Puedes editar Usuario y Clave"
                else -> "Servidor protegido por el creador"
            }
        }

        payloadBinding.tvPayloadLockedBanner.visibility = if (config.lockPayload) View.VISIBLE else View.GONE

        var showRenewForExpiry = false
        if (config.expiryDateMillis > 0L) {
            val diff = config.expiryDateMillis - System.currentTimeMillis()
            val fmt = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
            if (diff <= 0L) {
                binding.tvExpiryBadge.text = "Vencido (${fmt.format(Date(config.expiryDateMillis))}) • Es hora de renovar"
                binding.tvExpiryBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
                binding.btnSmartRenew.text = "Renovar Acceso Vencido (1 toque)"
                showRenewForExpiry = true
            } else {
                val days = diff / 86_400_000L
                val hrs = (diff % 86_400_000L) / 3_600_000L
                binding.tvExpiryBadge.text = "Vence en ${days}d ${hrs}h (${fmt.format(Date(config.expiryDateMillis))})"
                binding.tvExpiryBadge.setTextColor(
                    ContextCompat.getColor(this, if (days <= 2L) R.color.accent_amber else activeSecondaryColor)
                )
                if (days <= 2L) {
                    binding.btnSmartRenew.text = "Vence pronto (${days}d ${hrs}h) • Renovar ahora"
                    showRenewForExpiry = true
                }
            }
            binding.tvExpiryBadge.visibility = View.VISIBLE
        } else {
            binding.tvExpiryBadge.visibility = View.GONE
        }

        val isAuthError = VpnStateBus.state.value == VpnState.AUTH_ERROR
        binding.btnSmartRenew.visibility = if (showRenewForExpiry || isAuthError) View.VISIBLE else View.GONE

        val dark = ContextCompat.getColor(this, R.color.bg_primary)
        val txtPrim = ContextCompat.getColor(this, R.color.text_primary)
        val amber = ContextCompat.getColor(this, R.color.accent_amber)
        val strokeTint = ColorStateList.valueOf(withAlpha(activePrimaryColor, 100))
        val strokePx = (1.2f * resources.displayMetrics.density).toInt()

        connBinding.btnModePanel.strokeColor = strokeTint
        connBinding.btnModePanel.strokeWidth = strokePx
        connBinding.btnModeManual.strokeColor = strokeTint
        connBinding.btnModeManual.strokeWidth = strokePx

        val manualBlockedByPanel = config.usePanelMode && config.selectedPanelServerId.isNotBlank()

        if (config.usePanelMode) {
            connBinding.btnModePanel.backgroundTintList = ColorStateList.valueOf(activePrimaryColor)
            connBinding.btnModePanel.setTextColor(dark)
            connBinding.btnModePanel.iconTint = ColorStateList.valueOf(dark)

            connBinding.btnModeManual.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            connBinding.btnModeManual.setTextColor(if (manualBlockedByPanel) amber else txtPrim)
            connBinding.btnModeManual.text = "Host / IP Manual"
            connBinding.btnModeManual.setIconResource(if (manualBlockedByPanel) R.drawable.ic_lock else R.drawable.ic_edit)
            connBinding.btnModeManual.iconTint = ColorStateList.valueOf(if (manualBlockedByPanel) amber else txtPrim)
            connBinding.btnModeManual.alpha = if (manualBlockedByPanel) 0.72f else 1.0f

            connBinding.cardPanelServers.visibility = View.VISIBLE
            connBinding.tilProfileName.visibility = View.GONE
            connBinding.rowHostPort.visibility = View.GONE
            connBinding.tilPrivateKey.visibility = View.GONE
            connBinding.cardSslProxy.visibility = View.GONE

            renderPanelServersSection(config, resetScroll = false)
        } else {
            connBinding.btnModeManual.backgroundTintList = ColorStateList.valueOf(activePrimaryColor)
            connBinding.btnModeManual.setTextColor(dark)
            connBinding.btnModeManual.text = "Host / IP Manual"
            connBinding.btnModeManual.setIconResource(R.drawable.ic_edit)
            connBinding.btnModeManual.iconTint = ColorStateList.valueOf(dark)
            connBinding.btnModeManual.alpha = 1.0f

            connBinding.btnModePanel.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            connBinding.btnModePanel.setTextColor(txtPrim)
            connBinding.btnModePanel.iconTint = ColorStateList.valueOf(txtPrim)

            connBinding.cardPanelServers.visibility = View.GONE
            connBinding.tilProfileName.visibility = View.VISIBLE
            connBinding.rowHostPort.visibility = View.VISIBLE
            connBinding.tilPrivateKey.visibility = View.VISIBLE
            connBinding.cardSslProxy.visibility = View.VISIBLE
        }

        connBinding.etProfileName.setText(config.profileName)

        val sshHostLocked = config.lockServerAndProxy || config.usePanelMode
        val proxyLocked = (config.lockServerAndProxy && !config.unlockProxy) || config.usePanelMode

        if (sshHostLocked) {
            connBinding.etSshHost.setText("Servidor protegido")
            connBinding.etSshPort.setText("***")
            connBinding.etSniHost.setText("Protegido")
        } else {
            connBinding.etSshHost.setText(config.sshHost)
            connBinding.etSshPort.setText(config.sshPort.toString())
            connBinding.etSniHost.setText(config.sniHost)
        }

        if (proxyLocked) {
            connBinding.etProxyHost.setText("Protegido")
            connBinding.etProxyPort.setText("***")
        } else {
            connBinding.etProxyHost.setText(config.proxyHost)
            connBinding.etProxyPort.setText(config.proxyPort.toString())
        }

        connBinding.etSshHost.isEnabled = !sshHostLocked
        connBinding.etSshPort.isEnabled = !sshHostLocked
        connBinding.etSniHost.isEnabled = !sshHostLocked
        connBinding.switchUseTls.isEnabled = !sshHostLocked
        connBinding.etProxyHost.isEnabled = !proxyLocked
        connBinding.etProxyPort.isEnabled = !proxyLocked
        connBinding.switchUseTls.isChecked = config.useTls
        connBinding.tilSniHost.visibility = if (config.useTls) View.VISIBLE else View.GONE

        when {
            config.forceHwidAuth -> {
                connBinding.etUsername.setText("Reconocimiento HWID")
                connBinding.etPassword.setText("")
                connBinding.etPrivateKey.setText("")
            }
            config.lockCredentials -> {
                connBinding.etUsername.setText("Protegido")
                connBinding.etPassword.setText("")
                connBinding.etPrivateKey.setText("")
            }
            else -> {
                connBinding.etUsername.setText(config.username)
                connBinding.etPassword.setText(config.password)
                connBinding.etPrivateKey.setText(config.privateKey)
            }
        }
        val credEditable = !config.lockCredentials && !config.forceHwidAuth
        connBinding.etUsername.isEnabled = credEditable
        connBinding.etPassword.isEnabled = credEditable
        connBinding.etPrivateKey.isEnabled = credEditable

        binding.btnDrawerGamingMode.text = if (config.gamingModeOnly && config.gamingAllowedApps.isNotEmpty()) {
            "Modo Gaming (Activo: ${config.gamingAllowedApps.size})"
        } else {
            "Modo Gaming (Apagado)"
        }
        binding.btnDrawerExcludedApps.text = "Aplicaciones Excluidas (${config.excludedApps.size})"
        binding.btnDrawerWifiShare.text = when {
            !config.allowWifiShare -> "Pasar Wi-Fi (Bloqueado)"
            config.wifiShareEnabled -> "Pasar Wi-Fi (Activo :${config.wifiSharePort})"
            else -> "Pasar Wi-Fi (Apagado)"
        }
        binding.btnDrawerNotices.text = if (panelData.notices.isNotEmpty()) {
            "Avisos del Panel (${panelData.notices.size})"
        } else {
            "Avisos del Panel"
        }

        if (config.lockPayload) {
            payloadBinding.etPayload.setText("Payload encriptado y bloqueado por el creador")
        } else {
            payloadBinding.etPayload.setText(config.payload)
        }
        val payEditable = !config.lockPayload
        payloadBinding.etPayload.isEnabled = payEditable
        payloadBinding.btnClearPayload.isEnabled = payEditable
        payloadBinding.chipPresetWs.isEnabled = payEditable
        payloadBinding.chipPresetDirectSplit.isEnabled = payEditable
        payloadBinding.chipPresetSslWs.isEnabled = payEditable
        payloadBinding.chipPresetProxyConnect.isEnabled = payEditable

        val totalMethods = 1 + config.fallbackMethods.size
        val fbCount = config.fallbackMethods.size
        when {
            config.usePanelMode -> {
                payloadBinding.tvPayloadMethodsSummary.text = if (totalMethods > 1) {
                    "Este servidor del Panel incluye $totalMethods métodos con cambio automático (Failover)."
                } else {
                    "Este servidor del Panel usa 1 método principal."
                }
                payloadBinding.btnManagePayloadMethods.isEnabled = false
                payloadBinding.btnManagePayloadMethods.alpha = 0.65f
                payloadBinding.btnManagePayloadMethods.text = "Métodos del Panel ($totalMethods)"
            }
            config.lockPayload || config.lockServerAndProxy -> {
                payloadBinding.tvPayloadMethodsSummary.text = if (totalMethods > 1) {
                    "Archivo protegido con $totalMethods métodos automáticos (Principal + $fbCount respaldo/s)."
                } else {
                    "Configuración protegida por el creador."
                }
                payloadBinding.btnManagePayloadMethods.isEnabled = false
                payloadBinding.btnManagePayloadMethods.alpha = 0.65f
                payloadBinding.btnManagePayloadMethods.text = "Métodos protegidos ($totalMethods)"
            }
            else -> {
                payloadBinding.tvPayloadMethodsSummary.text = if (fbCount > 0) {
                    "Tienes 1 método principal + $fbCount método(s) de respaldo activos (Failover automático)."
                } else {
                    "Si el Método 1 falla, la app cambia automáticamente al Método 2, 3, etc."
                }
                payloadBinding.btnManagePayloadMethods.isEnabled = true
                payloadBinding.btnManagePayloadMethods.alpha = 1.0f
                payloadBinding.btnManagePayloadMethods.text = if (fbCount == 0) {
                    "Agregar / Editar Métodos (0 respaldos)"
                } else {
                    "Editar Métodos de Respaldo ($fbCount activo/s)"
                }
            }
        }

        updateFileBannerTab(config.configNote.trim())
    }

    private fun collectConfigFromUi(): VpnConfig {
        val sshHostLocked = activeConfig.lockServerAndProxy || activeConfig.usePanelMode
        val proxyLocked = (activeConfig.lockServerAndProxy && !activeConfig.unlockProxy) || activeConfig.usePanelMode
        val credLocked = activeConfig.lockCredentials || activeConfig.forceHwidAuth
        val payLocked = activeConfig.lockPayload

        val rawHost = if (sshHostLocked) activeConfig.sshHost else connBinding.etSshHost.text?.toString()?.trim().orEmpty()
        var cleanHost = rawHost
        var portFromHost: Int? = null
        if (!sshHostLocked && rawHost.contains(":") && !rawHost.contains(";") && rawHost.count { it == ':' } == 1) {
            val parts = rawHost.split(":")
            val p = parts[1].trim().toIntOrNull()
            if (p != null && p in 1..65535) {
                cleanHost = parts[0].trim()
                portFromHost = p
            }
        }

        val sshPort = if (sshHostLocked) activeConfig.sshPort else (portFromHost ?: connBinding.etSshPort.text?.toString()?.toIntOrNull()?.coerceIn(1, 65535) ?: 22)
        val proxyHost = if (proxyLocked) activeConfig.proxyHost else connBinding.etProxyHost.text?.toString()?.trim().orEmpty()
        val proxyPort = if (proxyLocked) activeConfig.proxyPort else (connBinding.etProxyPort.text?.toString()?.toIntOrNull()?.coerceIn(1, 65535) ?: 80)

        return activeConfig.copy(
            profileName = if (activeConfig.usePanelMode) {
                activeConfig.profileName
            } else {
                connBinding.etProfileName.text?.toString()?.trim().orEmpty().ifBlank { "Servidor HC YONI" }
            },
            sshHost = cleanHost,
            sshPort = sshPort,
            proxyHost = proxyHost,
            proxyPort = proxyPort,
            useTls = if (sshHostLocked) activeConfig.useTls else connBinding.switchUseTls.isChecked,
            sniHost = if (sshHostLocked) activeConfig.sniHost else connBinding.etSniHost.text?.toString()?.trim().orEmpty(),
            username = if (credLocked) activeConfig.username else connBinding.etUsername.text?.toString()?.trim().orEmpty(),
            password = if (credLocked) activeConfig.password else connBinding.etPassword.text?.toString().orEmpty(),
            privateKey = if (credLocked) activeConfig.privateKey else connBinding.etPrivateKey.text?.toString().orEmpty(),
            payload = if (payLocked) activeConfig.payload else payloadBinding.etPayload.text?.toString().orEmpty(),
            useHwidWhenEmpty = true
        )
    }

    private fun subscribeVpnFlows() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    VpnStateBus.state.collect { st ->
                        val msg = VpnStateBus.statusMessage.value
                        drawState(st, msg)
                        if (st == VpnState.CONNECTED && !syncedDuringCurrentVpn) {
                            lastShownAuthErrorKey = ""
                            syncedDuringCurrentVpn = true
                            delay(1_200)
                            refreshPanelDataFromNetwork(silent = true, forceUiRefresh = true)
                        } else if (st == VpnState.CONNECTING || st == VpnState.DISCONNECTED) {
                            lastShownAuthErrorKey = ""
                            if (st == VpnState.DISCONNECTED) syncedDuringCurrentVpn = false
                        } else if (st == VpnState.AUTH_ERROR) {
                            syncedDuringCurrentVpn = false
                            val errKey = msg.ifBlank { "AUTH_ERROR" }
                            if (errKey != lastShownAuthErrorKey && !hasMandatoryUpdate()) {
                                lastShownAuthErrorKey = errKey
                                openSmartRenewalDialog(
                                    customTitle = "Renovar / Activar Acceso",
                                    customMessage = "$msg\n\nToca 'Renovar por WhatsApp' o 'Abrir Tienda' para renovar o registrar tu HWID ahora mismo."
                                )
                            }
                        } else if (st.isErrorState()) {
                            syncedDuringCurrentVpn = false
                        }
                    }
                }
                launch {
                    VpnStateBus.connectedServerId.collect { srvId ->
                        if (srvId.isNotBlank() && isVpnActiveNow() && srvId != activeConfig.selectedPanelServerId) {
                            val matched = panelData.servers.firstOrNull { it.id == srvId }
                            if (matched != null) {
                                val reconciled = buildConfigFromPanelServer(matched, activeConfig)
                                ConfigStore.saveConfig(this@MainActivity, reconciled)
                                applyConfigToUi(reconciled)
                            }
                        }
                    }
                }
                launch { VpnStateBus.statusMessage.collect { drawState(VpnStateBus.state.value, it) } }
                launch { VpnStateBus.stats.collect { drawStats(it) } }
                launch { VpnStateBus.logs.collect { drawLogs(it) } }
                launch {
                    while (isActive) {
                        delay(LIVE_SYNC_INTERVAL_MS)
                        refreshPanelDataFromNetwork(silent = true, forceUiRefresh = false)
                    }
                }
            }
        }
    }

    private fun updateFileBannerTab(fileBanner: String) {
        val hasBanner = fileBanner.isNotEmpty()
        val tvOn = ConfigStore.isTvModeEnabled(this)
        val changedContent = fileBanner != lastBannerContent
        lastBannerContent = fileBanner

        if (hasBanner && changedContent) {
            bannerBinding.tvBannerPageTitle.text = "BANNER DEL SERVIDOR"
            SaveAndDialogsHelper.renderHtmlIntoWebView(bannerBinding.webBannerPage, fileBanner)
        } else if (!hasBanner && showingBannerTab) {
            bannerBinding.webBannerPage.loadUrl("about:blank")
        }

        if (hasBanner != showingBannerTab || tvOn != tabOrderTvMode) {
            showingBannerTab = hasBanner
            tabOrderTvMode = tvOn
            tabPages = buildTabList(includeBanner = hasBanner)
            pagerAdapter?.notifyDataSetChanged()
            binding.tabLayout.post {
                TvModeHelper.prepareInteractiveHierarchy(binding.tabLayout, tvOn)
            }
            binding.viewPager.post { binding.viewPager.setCurrentItem(0, false) }
        } else if (hasBanner && changedContent && !tvOn) {
            binding.viewPager.post { binding.viewPager.setCurrentItem(0, true) }
        }
    }

    private fun drawState(state: VpnState, message: String) {
        binding.tvConnectionSubtitle.text = message
        val dark = ContextCompat.getColor(this, R.color.bg_primary)
        val blue = ContextCompat.getColor(this, R.color.accent_blue)
        val amber = ContextCompat.getColor(this, R.color.accent_amber)
        val red = ContextCompat.getColor(this, R.color.accent_red)
        val gray = ContextCompat.getColor(this, R.color.text_secondary)

        val nearExpiry = activeConfig.expiryDateMillis > 0L &&
            ((activeConfig.expiryDateMillis - System.currentTimeMillis()) <= 2L * 86_400_000L)

        when (state) {
            VpnState.DISCONNECTED -> {
                binding.badgeStatus.text = getString(R.string.status_disconnected)
                binding.badgeStatus.setTextColor(gray)
                binding.btnConnectToggle.text = getString(R.string.btn_connect)
                binding.btnConnectToggle.backgroundTintList = ColorStateList.valueOf(activePrimaryColor)
                binding.btnConnectToggle.setTextColor(dark)
                binding.btnConnectToggle.iconTint = ColorStateList.valueOf(dark)
                binding.tvDuration.text = "0h 00m 00s"
                binding.tvDuration.setTextColor(gray)
                binding.btnSmartRenew.visibility = if (nearExpiry) View.VISIBLE else View.GONE
            }
            VpnState.CONNECTING -> {
                binding.badgeStatus.text = getString(R.string.status_connecting)
                binding.badgeStatus.setTextColor(amber)
                binding.btnConnectToggle.text = "CANCELAR"
                binding.btnConnectToggle.backgroundTintList = ColorStateList.valueOf(amber)
                binding.btnConnectToggle.setTextColor(dark)
                binding.btnConnectToggle.iconTint = ColorStateList.valueOf(dark)
                binding.btnSmartRenew.visibility = if (nearExpiry) View.VISIBLE else View.GONE
            }
            VpnState.CONNECTED_NO_TRAFFIC -> {
                binding.badgeStatus.text = "SIN TRÁFICO"
                binding.badgeStatus.setTextColor(amber)
                binding.btnConnectToggle.text = getString(R.string.btn_disconnect)
                binding.btnConnectToggle.backgroundTintList = ColorStateList.valueOf(amber)
                binding.btnConnectToggle.setTextColor(dark)
                binding.btnConnectToggle.iconTint = ColorStateList.valueOf(dark)
                binding.tvDuration.setTextColor(amber)
                binding.btnSmartRenew.visibility = if (nearExpiry) View.VISIBLE else View.GONE
            }
            VpnState.RECONNECTING -> {
                binding.badgeStatus.text = "RECUPERANDO"
                binding.badgeStatus.setTextColor(amber)
                binding.btnConnectToggle.text = getString(R.string.btn_disconnect)
                binding.btnConnectToggle.backgroundTintList = ColorStateList.valueOf(blue)
                binding.btnConnectToggle.setTextColor(Color.WHITE)
                binding.btnConnectToggle.iconTint = ColorStateList.valueOf(Color.WHITE)
                binding.btnSmartRenew.visibility = if (nearExpiry) View.VISIBLE else View.GONE
            }
            VpnState.CONNECTED -> {
                binding.badgeStatus.text = getString(R.string.status_connected)
                binding.badgeStatus.setTextColor(activeSecondaryColor)
                binding.btnConnectToggle.text = getString(R.string.btn_disconnect)
                binding.btnConnectToggle.backgroundTintList = ColorStateList.valueOf(red)
                binding.btnConnectToggle.setTextColor(Color.WHITE)
                binding.btnConnectToggle.iconTint = ColorStateList.valueOf(Color.WHITE)
                binding.tvDuration.setTextColor(activeSecondaryColor)
                binding.btnSmartRenew.visibility = if (nearExpiry) View.VISIBLE else View.GONE
            }
            VpnState.AUTH_ERROR -> {
                binding.badgeStatus.text = "ERROR ACCESO"
                binding.badgeStatus.setTextColor(red)
                binding.btnConnectToggle.text = getString(R.string.btn_connect)
                binding.btnConnectToggle.backgroundTintList = ColorStateList.valueOf(activePrimaryColor)
                binding.btnConnectToggle.setTextColor(dark)
                binding.btnConnectToggle.iconTint = ColorStateList.valueOf(dark)
                binding.tvDuration.text = "0h 00m 00s"
                binding.tvDuration.setTextColor(gray)
                binding.btnSmartRenew.text = "Activar HWID / Renovar Acceso (1 toque)"
                binding.btnSmartRenew.visibility = View.VISIBLE
            }
            VpnState.SERVER_ERROR -> {
                binding.badgeStatus.text = "ERROR SERVIDOR"
                binding.badgeStatus.setTextColor(red)
                binding.btnConnectToggle.text = getString(R.string.btn_connect)
                binding.btnConnectToggle.backgroundTintList = ColorStateList.valueOf(activePrimaryColor)
                binding.btnConnectToggle.setTextColor(dark)
                binding.btnConnectToggle.iconTint = ColorStateList.valueOf(dark)
                binding.tvDuration.text = "0h 00m 00s"
                binding.tvDuration.setTextColor(gray)
                binding.btnSmartRenew.visibility = if (nearExpiry) View.VISIBLE else View.GONE
            }
            VpnState.ERROR -> {
                binding.badgeStatus.text = "ERROR"
                binding.badgeStatus.setTextColor(red)
                binding.btnConnectToggle.text = getString(R.string.btn_connect)
                binding.btnConnectToggle.backgroundTintList = ColorStateList.valueOf(activePrimaryColor)
                binding.btnConnectToggle.setTextColor(dark)
                binding.btnConnectToggle.iconTint = ColorStateList.valueOf(dark)
                binding.tvDuration.text = "0h 00m 00s"
                binding.tvDuration.setTextColor(gray)
                binding.btnSmartRenew.visibility = if (nearExpiry) View.VISIBLE else View.GONE
            }
        }
    }

    private fun drawStats(stats: TrafficStats) {
        binding.tvDownSpeed.text = "↓ ${formatSize(stats.rxRateBps)}/s"
        binding.tvUpSpeed.text = "↑ ${formatSize(stats.txRateBps)}/s"
        binding.tvTotalTraffic.text = "Total: ${formatSize(stats.rxBytes + stats.txBytes)}"
        val st = VpnStateBus.state.value
        if (stats.connectedSinceMs > 0L && (st == VpnState.CONNECTED || st == VpnState.CONNECTED_NO_TRAFFIC)) {
            val sec = ((System.currentTimeMillis() - stats.connectedSinceMs) / 1000L).coerceAtLeast(0L)
            binding.tvDuration.text = String.format(
                Locale.US,
                "%dh %02dm %02ds",
                sec / 3600L,
                (sec % 3600L) / 60L,
                sec % 60L
            )
            binding.tvDuration.setTextColor(
                if (st == VpnState.CONNECTED) activeSecondaryColor
                else ContextCompat.getColor(this, R.color.accent_amber)
            )
        }
    }

    private fun drawLogs(entries: List<LogEntry>) {
        if (entries.isEmpty()) {
            logsBinding.tvLogs.text = "Sin registros aún. Toca CONECTAR para ver el túnel."
            return
        }
        val green = ContextCompat.getColor(this, R.color.accent_green)
        val amber = ContextCompat.getColor(this, R.color.accent_amber)
        val red = ContextCompat.getColor(this, R.color.accent_red)
        val cyan = ContextCompat.getColor(this, R.color.accent_cyan)
        val light = ContextCompat.getColor(this, R.color.text_primary)

        val sb = SpannableStringBuilder()
        entries.forEachIndexed { idx, e ->
            if (e.isHtmlBanner) {
                val htmlPrepared = linkifyHtmlSafely(
                    e.message.replace(
                        Regex("(?i)<hr\\s*/?>"),
                        "<br><font color=\"#A855F7\">━━━━━━━━━━━━━━━━━━━━</font><br>"
                    )
                )
                val spanned = HtmlCompat.fromHtml(htmlPrepared, HtmlCompat.FROM_HTML_MODE_LEGACY)
                sb.append(spanned)
            } else {
                val start = sb.length
                sb.append("[${e.timestamp}] [${e.tag}] ${e.message}")
                val col = when (e.level) {
                    LogLevel.SUCCESS -> green
                    LogLevel.WARN -> amber
                    LogLevel.ERROR -> red
                    LogLevel.INFO -> if (e.tag == "Payload") cyan else light
                }
                sb.setSpan(ForegroundColorSpan(col), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (idx < entries.lastIndex) sb.append('\n')
        }
        logsBinding.tvLogs.text = sb
        logsBinding.scrollLogs.post { logsBinding.scrollLogs.fullScroll(View.FOCUS_DOWN) }
    }

    private fun linkifyHtmlSafely(html: String): String {
        val pattern = Regex("(?is)(<a\\b[^>]*>.*?</a>)|(https?://[^\\s<>\"']+)")
        return pattern.replace(html) { match ->
            val existing = match.groups[1]?.value
            if (existing != null) existing
            else {
                val url = match.groups[2]?.value.orEmpty()
                "<a href=\"$url\">$url</a>"
            }
        }
    }

    private fun launchWhatsApp() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/5493873063499")))
        } catch (_: Exception) {
            copyClipboard("WhatsApp", "3873063499", "Número 3873063499 copiado")
        }
    }

    private fun copyClipboard(label: String, text: String, feedback: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        showMsg(feedback)
    }

    private fun showMsg(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
        else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
    }

    companion object {
        private const val LIVE_SYNC_INTERVAL_MS = 3_500L
        private const val ID_BANNER = 1L
        private const val ID_CONN = 2L
        private const val ID_PAYLOAD = 3L
        private const val ID_LOGS = 4L
    }
}
