package com.hcyoni.vpn.ui

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.method.LinkMovementMethod
import android.text.style.ForegroundColorSpan
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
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
import com.hcyoni.vpn.model.TrafficStats
import com.hcyoni.vpn.model.VpnConfig
import com.hcyoni.vpn.model.VpnState
import com.hcyoni.vpn.util.BatteryAndSystemHelper
import com.hcyoni.vpn.util.PanelNotificationHelper
import com.hcyoni.vpn.util.SecurityAndDeviceHelper
import com.hcyoni.vpn.vpn.HcYoniVpnService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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

    private var tabPages: List<TabPageItem> = emptyList()
    private var pagerAdapter: RecyclerView.Adapter<RecyclerView.ViewHolder>? = null
    private var showingBannerTab = false
    private var tabOrderTvMode = false
    private var syncedDuringCurrentVpn = false
    private var lastPanelSyncMs = 0L
    private var promptedAutoOptimizerThisSession = false
    private var tvFocusListener: ViewTreeObserver.OnGlobalFocusChangeListener? = null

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

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            PanelNotificationHelper.dispatchSystemNoticesIfNeeded(this, panelData.notices)
        }
        prepareAndStartVpn()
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
        initClickEvents()
        initTvNavigationHooks()

        panelData = PanelRepository.loadCached(this)
        applySavedTheme()

        val tvAutoOn = ConfigStore.isTvModeEnabled(this)
        var initialConfig = reconcileConfigWithTunnel(ConfigStore.loadConfig(this))
        if (tvAutoOn && !initialConfig.usePanelMode && !initialConfig.hasAnyLock() && initialConfig.sshHost.isBlank()) {
            initialConfig = initialConfig.copy(usePanelMode = true)
            ConfigStore.saveConfig(this, initialConfig)
        }
        applyConfigToUi(initialConfig)
        applyTvModeUi(focusDefaultOnEnable = tvAutoOn)

        subscribeVpnFlows()
        handleIncomingIntent(intent)

        PanelUiHelper.checkAndShowUpdateDialog(this, panelData.appUpdate)
        if (!hasMandatoryUpdate()) {
            PanelUiHelper.showUnreadNoticesIfAny(this, panelData.notices)
        }

        refreshPanelDataFromNetwork(silent = true)
    }

    override fun onStart() {
        super.onStart()
        VpnStateBus.setUiVisible(this, true)
        VpnStateBus.syncFromDisk(this, onlyLogs = false)
        binding.mainCyberBg.setAnimationRunning(true)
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

        val now = System.currentTimeMillis()
        if (now - lastPanelSyncMs >= 45_000L) {
            refreshPanelDataFromNetwork(silent = true)
        }
    }

    override fun onStop() {
        VpnStateBus.setUiVisible(this, false)
        binding.mainCyberBg.setAnimationRunning(false)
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

        val profile = BatteryAndSystemHelper.detectDeviceProfile(this)
        if (profile.isBackgroundRestricted && !promptedAutoOptimizerThisSession && !hasMandatoryUpdate()) {
            promptedAutoOptimizerThisSession = true
            SaveAndDialogsHelper.showAutoOptimizationSuggestionDialog(
                this,
                "El sistema marcó a HC YONI como restringida en segundo plano y puede cortarse."
            ) {
                SaveAndDialogsHelper.showBatteryProtectionDialog(this)
            }
        }
    }

    override fun onDestroy() {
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

    private fun initTvNavigationHooks() {
        binding.drawerLayout.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerOpened(drawerView: View) {
                if (ConfigStore.isTvModeEnabled(this@MainActivity)) {
                    binding.btnDrawerStore.post { binding.btnDrawerStore.requestFocus() }
                }
            }

            override fun onDrawerClosed(drawerView: View) {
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

    private fun applyTvModeUi(focusDefaultOnEnable: Boolean = false) {
        val tvOn = ConfigStore.isTvModeEnabled(this)
        binding.btnDrawerTvMode.text = if (tvOn) {
            "📺 Modo TV (Control Remoto): Activado"
        } else {
            "📺 Modo TV (Control Remoto): Apagado"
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
                    binding.tvModeFocusedLabel.text = "📍 Marcado: $label"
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
            "✅ Optimizado ($shortLabel)"
        } else {
            "⚠️ Optimizar para $shortLabel"
        }
    }

    private fun maybeSuggestOptimizationOnInstability(state: VpnState, message: String) {
        if (promptedAutoOptimizerThisSession || hasMandatoryUpdate()) return
        if (state != VpnState.ERROR && state != VpnState.RECONNECTING) return

        val isAccountOrConfigIssue = message.contains("vencid", ignoreCase = true) ||
            message.contains("HWID", ignoreCase = true) ||
            message.contains("Configura", ignoreCase = true) ||
            message.contains("Usuario", ignoreCase = true) ||
            message.contains("contraseña", ignoreCase = true) ||
            message.contains("Root", ignoreCase = true) ||
            message.contains("Datos Móviles", ignoreCase = true)
        if (isAccountOrConfigIssue) return

        val profile = BatteryAndSystemHelper.detectDeviceProfile(this)
        if (!profile.needsAttention) return

        promptedAutoOptimizerThisSession = true
        SaveAndDialogsHelper.showAutoOptimizationSuggestionDialog(
            this,
            "Si notas cortes, lentitud o problemas al mantener la conexión, optimiza los permisos de batería para tu equipo."
        ) {
            SaveAndDialogsHelper.showBatteryProtectionDialog(this)
        }
    }

    private fun applySavedTheme() {
        val chosen = PanelRepository.resolveTheme(panelData, ConfigStore.loadActiveThemeId(this))
        binding.mainCyberBg.applyTheme(chosen)
    }

    private fun reconcileConfigWithTunnel(base: VpnConfig): VpnConfig {
        val st = VpnStateBus.state.value
        val running = st == VpnState.CONNECTED || st == VpnState.CONNECTING || st == VpnState.RECONNECTING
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
            creatorTag = effectiveCreator
        )
    }

    private fun refreshPanelDataFromNetwork(silent: Boolean) {
        lifecycleScope.launch {
            if (!silent) showMsg("Actualizando servidores...")
            lastPanelSyncMs = System.currentTimeMillis()
            val fresh = withContext(Dispatchers.IO) {
                PanelRepository.syncFromPanel(this@MainActivity)
            }
            if (fresh != null) {
                panelData = fresh
                PanelRepository.applyPanelDefaultThemeIfNew(this@MainActivity, fresh)
                applySavedTheme()
                PanelNotificationHelper.dispatchSystemNoticesIfNeeded(this@MainActivity, fresh.notices)

                val current = if (activeConfig.usePanelMode) activeConfig else collectConfigFromUi()
                if (current.usePanelMode) {
                    val matched = fresh.servers.firstOrNull { it.id == current.selectedPanelServerId }
                    if (matched != null) {
                        val updatedCfg = buildConfigFromPanelServer(matched, current)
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

                if (!silent) showMsg("Actualizado (${fresh.servers.size} servidores disponibles)")
                PanelUiHelper.checkAndShowUpdateDialog(this@MainActivity, fresh.appUpdate)
                if (!hasMandatoryUpdate()) {
                    PanelUiHelper.showUnreadNoticesIfAny(this@MainActivity, fresh.notices)
                }
            } else if (!silent) {
                showMsg("No se pudo actualizar en este momento. Verifica tu conexión.")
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
            oldCfg.udpgwPort != newCfg.udpgwPort ||
            oldCfg.forceHwidAuth != newCfg.forceHwidAuth ||
            oldCfg.mobileDataOnly != newCfg.mobileDataOnly ||
            oldCfg.blockRoot != newCfg.blockRoot ||
            oldCfg.expiryDateMillis != newCfg.expiryDateMillis
    }

    private fun isVpnActiveNow(): Boolean {
        val st = VpnStateBus.state.value
        return st == VpnState.CONNECTED || st == VpnState.CONNECTING || st == VpnState.RECONNECTING
    }

    private fun handleIncomingIntent(incoming: Intent?) {
        if (incoming?.getBooleanExtra(PanelNotificationHelper.EXTRA_OPEN_NOTICES, false) == true) {
            incoming.removeExtra(PanelNotificationHelper.EXTRA_OPEN_NOTICES)
            PanelUiHelper.showNoticesListDialog(this, "📢 Avisos del Panel", panelData.notices)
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
        ViewCompat.setOnApplyWindowInsetsListener(binding.drawerPanel) { v, insets ->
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
                if (page.parent === container) return
                (page.parent as? ViewGroup)?.removeView(page)
                container.removeAllViews()
                container.addView(
                    page,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )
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

        connBinding.btnModePanel.setOnClickListener {
            if (activeConfig.usePanelMode) return@setOnClickListener
            val updated = collectConfigFromUi().copy(usePanelMode = true)
            ConfigStore.saveConfig(this, updated)
            applyConfigToUi(updated)
            refreshPanelDataFromNetwork(silent = true)
        }
        connBinding.btnModeManual.setOnClickListener {
            if (activeConfig.usePanelMode && activeConfig.selectedPanelServerId.isNotBlank()) {
                showAlertTvReady(
                    MaterialAlertDialogBuilder(this)
                        .setTitle("🔒 Host / IP Manual bloqueado")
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
            refreshPanelDataFromNetwork(silent = false)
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
                ConfigStore.saveActiveThemeId(this, chosen.id)
                binding.mainCyberBg.applyTheme(chosen)
                showMsg("Tema aplicado: ${chosen.name}")
            }
        }
        binding.btnDrawerNotices.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            PanelUiHelper.showNoticesListDialog(this, "📢 Avisos del Panel", panelData.notices)
        }
        binding.btnDrawerTvMode.setOnClickListener {
            val newTvState = !ConfigStore.isTvModeEnabled(this)
            ConfigStore.setTvModeEnabled(this, newTvState)
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            if (newTvState && !activeConfig.hasAnyLock() && !activeConfig.usePanelMode) {
                val updated = collectConfigFromUi().copy(usePanelMode = true)
                ConfigStore.saveConfig(this, updated)
                applyConfigToUi(updated)
            }
            applyTvModeUi(focusDefaultOnEnable = newTvState)
            showMsg(
                if (newTvState) "Modo TV activado • Servidores del Panel primero"
                else "Modo TV desactivado"
            )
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
                    if (VpnStateBus.state.value == VpnState.CONNECTED) {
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
                ConfigStore.saveConfig(this, updated)
                applyConfigToUi(updated)
                applyTvModeUi(focusDefaultOnEnable = ConfigStore.isTvModeEnabled(this))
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
                startService(Intent(this, HcYoniVpnService::class.java).apply { action = HcYoniVpnService.ACTION_DISCONNECT })
            } else {
                startConnectionFlow()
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
        logsBinding.btnCopyLogs.setOnClickListener {
            copyClipboard("HC YONI Logs", logsBinding.tvLogs.text?.toString().orEmpty(), "Registro copiado")
        }
        logsBinding.btnClearLogs.setOnClickListener { VpnStateBus.clearLogs() }
    }

    private fun onPanelServerClicked(item: PanelServerItem) {
        val current = collectConfigFromUi()
        val updated = buildConfigFromPanelServer(item, current)
        val sameServer = item.id == activeConfig.selectedPanelServerId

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
                    if (VpnStateBus.state.value != VpnState.DISCONNECTED) {
                        startService(Intent(this, HcYoniVpnService::class.java).apply { action = HcYoniVpnService.ACTION_DISCONNECT })
                    }
                    val blank = VpnConfig(
                        usePanelMode = activeConfig.usePanelMode || ConfigStore.isTvModeEnabled(this),
                        selectedPanelServerId = "",
                        useHwidWhenEmpty = true,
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

    private fun startConnectionFlow() {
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
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        prepareAndStartVpn()
    }

    private fun prepareAndStartVpn() {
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
        connBinding.tvLockNoticeSsh.visibility =
            if (config.lockServerAndProxy || config.lockCredentials || config.forceHwidAuth) View.VISIBLE else View.GONE
        payloadBinding.tvPayloadLockedBanner.visibility = if (config.lockPayload) View.VISIBLE else View.GONE

        if (config.expiryDateMillis > 0L) {
            val diff = config.expiryDateMillis - System.currentTimeMillis()
            val fmt = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
            if (diff <= 0L) {
                binding.tvExpiryBadge.text = "⏰ Vencido (${fmt.format(Date(config.expiryDateMillis))}) • ¡Es hora de renovar!"
                binding.tvExpiryBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
            } else {
                val days = diff / 86_400_000L
                val hrs = (diff % 86_400_000L) / 3_600_000L
                binding.tvExpiryBadge.text = "⏳ Vence en ${days}d ${hrs}h (${fmt.format(Date(config.expiryDateMillis))})"
                binding.tvExpiryBadge.setTextColor(
                    ContextCompat.getColor(this, if (days <= 2L) R.color.accent_amber else R.color.accent_green)
                )
            }
            binding.tvExpiryBadge.visibility = View.VISIBLE
        } else {
            binding.tvExpiryBadge.visibility = View.GONE
        }

        val cyan = ContextCompat.getColor(this, R.color.accent_cyan)
        val dark = ContextCompat.getColor(this, R.color.bg_primary)
        val txtPrim = ContextCompat.getColor(this, R.color.text_primary)
        val strokeTint = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.stroke_subtle))
        val strokePx = (1.2f * resources.displayMetrics.density).toInt()

        connBinding.btnModePanel.strokeColor = strokeTint
        connBinding.btnModePanel.strokeWidth = strokePx
        connBinding.btnModeManual.strokeColor = strokeTint
        connBinding.btnModeManual.strokeWidth = strokePx

        val manualBlockedByPanel = config.usePanelMode && config.selectedPanelServerId.isNotBlank()

        if (config.usePanelMode) {
            connBinding.btnModePanel.backgroundTintList = ColorStateList.valueOf(cyan)
            connBinding.btnModePanel.setTextColor(dark)
            connBinding.btnModeManual.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            connBinding.btnModeManual.setTextColor(txtPrim)
            connBinding.btnModeManual.text = if (manualBlockedByPanel) "🔒 Host / IP Manual" else "✏️ Host / IP Manual"
            connBinding.btnModeManual.alpha = if (manualBlockedByPanel) 0.55f else 1.0f

            connBinding.cardPanelServers.visibility = View.VISIBLE
            connBinding.tilProfileName.visibility = View.GONE
            connBinding.rowHostPort.visibility = View.GONE
            connBinding.tilPrivateKey.visibility = View.GONE
            connBinding.cardSslProxy.visibility = View.GONE

            val servers = panelData.servers
            if (servers.isEmpty()) {
                connBinding.llPanelServersList.visibility = View.GONE
                connBinding.tvPanelServersEmpty.visibility = View.VISIBLE
                connBinding.tvSelectedPanelServer.text = "Sin servidores disponibles por el momento"
            } else {
                connBinding.llPanelServersList.visibility = View.VISIBLE
                connBinding.tvPanelServersEmpty.visibility = View.GONE
                val matched = servers.firstOrNull { it.id == config.selectedPanelServerId }
                connBinding.tvSelectedPanelServer.text = if (matched != null) {
                    "Activo: ${matched.icon} ${matched.name}"
                } else {
                    "Toca un servidor de la lista para conectarte"
                }
                PanelUiHelper.populateServerList(
                    this,
                    connBinding.llPanelServersList,
                    servers,
                    config.selectedPanelServerId
                ) { chosen -> onPanelServerClicked(chosen) }
                TvModeHelper.prepareInteractiveHierarchy(
                    connBinding.llPanelServersList,
                    ConfigStore.isTvModeEnabled(this)
                )
            }
        } else {
            connBinding.btnModeManual.backgroundTintList = ColorStateList.valueOf(cyan)
            connBinding.btnModeManual.setTextColor(dark)
            connBinding.btnModeManual.text = "✏️ Host / IP Manual"
            connBinding.btnModeManual.alpha = 1.0f
            connBinding.btnModePanel.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            connBinding.btnModePanel.setTextColor(txtPrim)

            connBinding.cardPanelServers.visibility = View.GONE
            connBinding.tilProfileName.visibility = View.VISIBLE
            connBinding.rowHostPort.visibility = View.VISIBLE
            connBinding.tilPrivateKey.visibility = View.VISIBLE
            connBinding.cardSslProxy.visibility = View.VISIBLE
        }

        connBinding.etProfileName.setText(config.profileName)

        if (config.lockServerAndProxy || config.usePanelMode) {
            connBinding.etSshHost.setText("🔒 Servidor protegido")
            connBinding.etSshPort.setText("***")
            connBinding.etProxyHost.setText("🔒 Protegido")
            connBinding.etProxyPort.setText("***")
            connBinding.etSniHost.setText("🔒 Protegido")
        } else {
            connBinding.etSshHost.setText(config.sshHost)
            connBinding.etSshPort.setText(config.sshPort.toString())
            connBinding.etProxyHost.setText(config.proxyHost)
            connBinding.etProxyPort.setText(config.proxyPort.toString())
            connBinding.etSniHost.setText(config.sniHost)
        }
        val srvEditable = !config.lockServerAndProxy && !config.usePanelMode
        connBinding.etSshHost.isEnabled = srvEditable
        connBinding.etSshPort.isEnabled = srvEditable
        connBinding.etProxyHost.isEnabled = srvEditable
        connBinding.etProxyPort.isEnabled = srvEditable
        connBinding.etSniHost.isEnabled = srvEditable
        connBinding.switchUseTls.isEnabled = srvEditable
        connBinding.switchUseTls.isChecked = config.useTls
        connBinding.tilSniHost.visibility = if (config.useTls) View.VISIBLE else View.GONE

        when {
            config.forceHwidAuth -> {
                connBinding.etUsername.setText("🔑 Reconocimiento HWID")
                connBinding.etPassword.setText("")
                connBinding.etPrivateKey.setText("")
            }
            config.lockCredentials -> {
                connBinding.etUsername.setText("🔒 Protegido")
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
        binding.btnDrawerExcludedApps.text = "Aplicaciones excluidas (${config.excludedApps.size})"
        binding.btnDrawerWifiShare.text = when {
            !config.allowWifiShare -> "Pasar Wi-Fi (🔒 Bloqueado)"
            config.wifiShareEnabled -> "Pasar Wi-Fi (Activo :${config.wifiSharePort})"
            else -> "Pasar Wi-Fi (Apagado)"
        }
        binding.btnDrawerNotices.text = if (panelData.notices.isNotEmpty()) {
            "Avisos del Panel (${panelData.notices.size})"
        } else {
            "Avisos del Panel"
        }

        if (config.lockPayload) {
            payloadBinding.etPayload.setText("🔒 Payload encriptado y bloqueado por el creador")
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

        updateFileBannerTab(config.configNote.trim())
    }

    private fun collectConfigFromUi(): VpnConfig {
        val srvLocked = activeConfig.lockServerAndProxy || activeConfig.usePanelMode
        val credLocked = activeConfig.lockCredentials || activeConfig.forceHwidAuth
        val payLocked = activeConfig.lockPayload

        val rawHost = if (srvLocked) activeConfig.sshHost else connBinding.etSshHost.text?.toString()?.trim().orEmpty()
        var cleanHost = rawHost
        var portFromHost: Int? = null
        if (!srvLocked && rawHost.contains(":") && !rawHost.contains(";") && rawHost.count { it == ':' } == 1) {
            val parts = rawHost.split(":")
            val p = parts[1].trim().toIntOrNull()
            if (p != null && p in 1..65535) {
                cleanHost = parts[0].trim()
                portFromHost = p
            }
        }

        val sshPort = if (srvLocked) activeConfig.sshPort else (portFromHost ?: connBinding.etSshPort.text?.toString()?.toIntOrNull()?.coerceIn(1, 65535) ?: 22)
        val proxyHost = if (srvLocked) activeConfig.proxyHost else connBinding.etProxyHost.text?.toString()?.trim().orEmpty()
        val proxyPort = if (srvLocked) activeConfig.proxyPort else (connBinding.etProxyPort.text?.toString()?.toIntOrNull()?.coerceIn(1, 65535) ?: 80)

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
            useTls = if (srvLocked) activeConfig.useTls else connBinding.switchUseTls.isChecked,
            sniHost = if (srvLocked) activeConfig.sniHost else connBinding.etSniHost.text?.toString()?.trim().orEmpty(),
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
                        maybeSuggestOptimizationOnInstability(st, msg)
                        if (st == VpnState.CONNECTED && !syncedDuringCurrentVpn) {
                            syncedDuringCurrentVpn = true
                            delay(2_000)
                            refreshPanelDataFromNetwork(silent = true)
                        } else if (st == VpnState.DISCONNECTED) {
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
                        delay(180_000L)
                        refreshPanelDataFromNetwork(silent = true)
                    }
                }
            }
        }
    }

    private fun updateFileBannerTab(fileBanner: String) {
        val hasBanner = fileBanner.isNotEmpty()
        val tvOn = ConfigStore.isTvModeEnabled(this)
        val changedContent = fileBanner != lastBannerContent && hasBanner
        lastBannerContent = fileBanner

        if (hasBanner) {
            bannerBinding.tvBannerPageTitle.text = "📢 BANNER DEL SERVIDOR"
            SaveAndDialogsHelper.renderHtmlIntoWebView(bannerBinding.webBannerPage, fileBanner)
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
        val cyan = ContextCompat.getColor(this, R.color.accent_cyan)
        val blue = ContextCompat.getColor(this, R.color.accent_blue)
        val green = ContextCompat.getColor(this, R.color.accent_green)
        val amber = ContextCompat.getColor(this, R.color.accent_amber)
        val red = ContextCompat.getColor(this, R.color.accent_red)
        val gray = ContextCompat.getColor(this, R.color.text_secondary)

        when (state) {
            VpnState.DISCONNECTED -> {
                binding.badgeStatus.text = getString(R.string.status_disconnected)
                binding.badgeStatus.setTextColor(gray)
                binding.btnConnectToggle.text = getString(R.string.btn_connect)
                binding.btnConnectToggle.backgroundTintList = ColorStateList.valueOf(cyan)
                binding.tvDuration.text = "⏱ 0h 00m 00s"
                binding.tvDuration.setTextColor(gray)
            }
            VpnState.CONNECTING -> {
                binding.badgeStatus.text = getString(R.string.status_connecting)
                binding.badgeStatus.setTextColor(amber)
                binding.btnConnectToggle.text = "CANCELAR"
                binding.btnConnectToggle.backgroundTintList = ColorStateList.valueOf(amber)
            }
            VpnState.RECONNECTING -> {
                binding.badgeStatus.text = "RECONECTANDO"
                binding.badgeStatus.setTextColor(amber)
                binding.btnConnectToggle.text = getString(R.string.btn_disconnect)
                binding.btnConnectToggle.backgroundTintList = ColorStateList.valueOf(blue)
            }
            VpnState.CONNECTED -> {
                binding.badgeStatus.text = getString(R.string.status_connected)
                binding.badgeStatus.setTextColor(green)
                binding.btnConnectToggle.text = getString(R.string.btn_disconnect)
                binding.btnConnectToggle.backgroundTintList = ColorStateList.valueOf(red)
                binding.tvDuration.setTextColor(green)
            }
            VpnState.ERROR -> {
                binding.badgeStatus.text = "ERROR"
                binding.badgeStatus.setTextColor(red)
                binding.btnConnectToggle.text = getString(R.string.btn_connect)
                binding.btnConnectToggle.backgroundTintList = ColorStateList.valueOf(cyan)
                binding.tvDuration.text = "⏱ 0h 00m 00s"
                binding.tvDuration.setTextColor(gray)
            }
        }
    }

    private fun drawStats(stats: TrafficStats) {
        binding.tvDownSpeed.text = "↓ ${formatSize(stats.rxRateBps)}/s"
        binding.tvUpSpeed.text = "↑ ${formatSize(stats.txRateBps)}/s"
        binding.tvTotalTraffic.text = "Total: ${formatSize(stats.rxBytes + stats.txBytes)}"
        if (stats.connectedSinceMs > 0L && VpnStateBus.state.value == VpnState.CONNECTED) {
            val sec = ((System.currentTimeMillis() - stats.connectedSinceMs) / 1000L).coerceAtLeast(0L)
            binding.tvDuration.text = String.format(
                Locale.US,
                "⏱ %dh %02dm %02ds",
                sec / 3600L,
                (sec % 3600L) / 60L,
                sec % 60L
            )
            binding.tvDuration.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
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
        private const val ID_BANNER = 1L
        private const val ID_CONN = 2L
        private const val ID_PAYLOAD = 3L
        private const val ID_LOGS = 4L
    }
}
