package com.hcyoni.vpn.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.net.wifi.WifiManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.hcyoni.vpn.R
import com.hcyoni.vpn.data.ConfigStore
import com.hcyoni.vpn.data.PanelRepository
import com.hcyoni.vpn.data.VpnStateBus
import com.hcyoni.vpn.model.LogLevel
import com.hcyoni.vpn.model.TrafficStats
import com.hcyoni.vpn.model.VpnConfig
import com.hcyoni.vpn.model.VpnState
import com.hcyoni.vpn.ssh.LocalSocks5Server
import com.hcyoni.vpn.ssh.SshAuthException
import com.hcyoni.vpn.ssh.SshTunnelManager
import com.hcyoni.vpn.ssh.WifiShareProxyServer
import com.hcyoni.vpn.util.PanelNotificationHelper
import com.hcyoni.vpn.util.SecurityAndDeviceHelper
import hev.htproxy.TProxyService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.net.ConnectException
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.net.ssl.SSLException

class HcYoniVpnService : VpnService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sshManager = SshTunnelManager()

    private var socksServer: LocalSocks5Server? = null
    private var wifiShareServer: WifiShareProxyServer? = null
    private var tunInterface: ParcelFileDescriptor? = null
    private var engineJob: Job? = null
    private var statsJob: Job? = null
    private var backgroundPanelSyncJob: Job? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile
    private var shouldRun = false

    @Volatile
    private var runningConfigFingerprint = ""

    @Volatile
    private var underlyingNetwork: Network? = null
    private var networkCallbackRegistered = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            underlyingNetwork = network
            try {
                setUnderlyingNetworks(arrayOf(network))
            } catch (_: Exception) {
            }
        }

        override fun onLost(network: Network) {
            if (underlyingNetwork == network) {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val fallback = cm?.allNetworks?.firstOrNull { net ->
                    if (net == network) return@firstOrNull false
                    val caps = cm.getNetworkCapabilities(net)
                    caps != null &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                }
                underlyingNetwork = fallback
                try {
                    setUnderlyingNetworks(if (fallback != null) arrayOf(fallback) else null)
                } catch (_: Exception) {
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        VpnStateBus.initAsService(this)
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
        } catch (_: Throwable) {
        }
        ensureNotificationChannel()
        registerNetworkTracking()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        VpnStateBus.initAsService(this)
        ensureNotificationChannel()
        startForegroundCompat(buildNotification("Preparando túnel SSH..."))

        if (intent?.action == ACTION_DISCONNECT) {
            stopVpnCompletely(userInitiated = true)
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_REFRESH_WIFI_SHARE) {
            if (!shouldRun) {
                stopForegroundAndSelf()
                return START_NOT_STICKY
            }
            val cfg = ConfigStore.loadConfig(this)
            serviceScope.launch { applyWifiShareState(cfg) }
            return START_STICKY
        }

        val intentConfig = intent?.getStringExtra(EXTRA_CONFIG_JSON)?.takeIf { it.isNotBlank() }?.let { raw ->
            try {
                VpnConfig.fromJson(raw).also { ConfigStore.saveConfig(this, it) }
            } catch (_: Exception) {
                null
            }
        }

        val config = intentConfig ?: ConfigStore.loadConfig(this)

        if (intent?.action == ACTION_RECONNECT_TUN || intent?.action == ACTION_SWITCH_SERVER) {
            val validation = validateSecurityConstraints(config)
            if (validation != null) {
                VpnStateBus.log("Seguridad", validation.first, LogLevel.ERROR)
                stopWithError(validation.first, validation.second)
                return START_NOT_STICKY
            }

            if (intent.action == ACTION_RECONNECT_TUN && !shouldRun) {
                stopForegroundAndSelf()
                return START_NOT_STICKY
            }

            VpnStateBus.log(
                "VPN",
                if (intent.action == ACTION_SWITCH_SERVER) "Cambiando a servidor: ${config.profileName}..."
                else "Aplicando cambios de apps / Modo Gaming...",
                LogLevel.INFO
            )
            shouldRun = true
            ConfigStore.setLastConnected(this, true)
            VpnWatchdogReceiver.scheduleWatchdog(this)
            acquireLocks()
            engineJob?.cancel()
            statsJob?.cancel()
            teardownPipeline()
            runningConfigFingerprint = buildConfigFingerprint(config)
            VpnStateBus.updateConnectionMeta(config.selectedPanelServerId, config.profileName)
            startEngine(config)
            startBackgroundPanelSyncLoop()
            return START_STICKY
        }

        val validation = validateSecurityConstraints(config)
        if (validation != null) {
            VpnStateBus.log("Seguridad", validation.first, LogLevel.ERROR)
            stopWithError(validation.first, validation.second)
            return START_NOT_STICKY
        }

        val newFingerprint = buildConfigFingerprint(config)
        val serverChangedWhileRunning = shouldRun && engineJob?.isActive == true &&
            newFingerprint != runningConfigFingerprint

        if (!shouldRun || engineJob?.isActive != true || serverChangedWhileRunning) {
            if (serverChangedWhileRunning) {
                engineJob?.cancel()
                statsJob?.cancel()
                teardownPipeline()
            }
            shouldRun = true
            runningConfigFingerprint = newFingerprint
            ConfigStore.setLastConnected(this, true)
            VpnWatchdogReceiver.scheduleWatchdog(this)
            acquireLocks()
            VpnStateBus.updateConnectionMeta(config.selectedPanelServerId, config.profileName)
            startEngine(config)
            startBackgroundPanelSyncLoop()
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (shouldRun) {
            VpnWatchdogReceiver.scheduleWatchdog(this)
            VpnStateBus.log("VPN", "App en segundo plano; túnel activo y protegido", LogLevel.INFO)
        }
    }

    override fun onRevoke() {
        VpnStateBus.log("VPN", "Permiso VPN revocado por el sistema o usuario", LogLevel.WARN)
        stopVpnCompletely(userInitiated = true)
        super.onRevoke()
    }

    override fun onDestroy() {
        shouldRun = false
        backgroundPanelSyncJob?.cancel()
        unregisterNetworkTracking()
        teardownPipeline()
        releaseLocks()
        if (!VpnStateBus.state.value.isErrorState()) {
            VpnStateBus.resetStats()
            VpnStateBus.updateState(VpnState.DISCONNECTED, "Desconectado")
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startBackgroundPanelSyncLoop() {
        if (backgroundPanelSyncJob?.isActive == true) return
        backgroundPanelSyncJob = serviceScope.launch {
            while (isActive && shouldRun) {
                delay(120_000L)
                if (!shouldRun) break
                if (VpnStateBus.state.value != VpnState.CONNECTED) continue
                if (VpnStateBus.isUiVisible(this@HcYoniVpnService)) continue

                val sync = PanelRepository.syncFromPanelLive(this@HcYoniVpnService) ?: continue
                PanelNotificationHelper.dispatchSystemNoticesIfNeeded(
                    this@HcYoniVpnService,
                    sync.response.notices
                )
                if (!sync.changed) continue

                PanelRepository.applyPanelDefaultThemeIfNew(this@HcYoniVpnService, sync.response)
                val current = ConfigStore.loadConfig(this@HcYoniVpnService)
                val resolved = PanelRepository.resolveActivePanelServer(current, sync.response)
                if (resolved != current) {
                    ConfigStore.saveConfig(this@HcYoniVpnService, resolved)
                    val newFp = buildConfigFingerprint(resolved)
                    if (newFp != runningConfigFingerprint && shouldRun) {
                        runningConfigFingerprint = newFp
                        engineJob?.cancel()
                        statsJob?.cancel()
                        teardownPipeline()
                        VpnStateBus.updateConnectionMeta(resolved.selectedPanelServerId, resolved.profileName)
                        startEngine(resolved)
                    }
                }
            }
        }
    }

    private fun buildConfigFingerprint(config: VpnConfig): String {
        val fbFp = config.fallbackMethods.joinToString(",") {
            "${it.sshHost}:${it.sshPort}:${it.proxyHost}:${it.proxyPort}:${it.useTls}:${it.sniHost}:${it.payload.hashCode()}:${it.udpgwPort}"
        }
        return listOf(
            config.usePanelMode,
            config.selectedPanelServerId,
            config.sshHost,
            config.sshPort,
            config.proxyHost,
            config.proxyPort,
            config.useTls,
            config.sniHost,
            config.username,
            config.payload.hashCode(),
            fbFp,
            config.udpgwPort,
            config.forceHwidAuth,
            config.mobileDataOnly,
            config.blockRoot,
            config.expiryDateMillis
        ).joinToString("|")
    }

    private fun visibleServerLabel(config: VpnConfig): String {
        return if (config.lockServerAndProxy || config.usePanelMode) {
            config.profileName.ifBlank { "Servidor protegido" }
        } else {
            "${config.sshHost}:${config.sshPort}"
        }
    }

    private fun findSshAuthException(t: Throwable?): SshAuthException? {
        var cur = t
        var depth = 0
        while (cur != null && depth++ < 10) {
            if (cur is SshAuthException) return cur
            cur = cur.cause
        }
        return null
    }

    private fun sanitizeTunnelError(config: VpnConfig, t: Throwable): String {
        val hideServer = config.lockServerAndProxy || config.usePanelMode || config.lockPayload
        if (!hideServer) {
            return t.message ?: "Error de conexión"
        }

        var cur: Throwable? = t
        while (cur != null) {
            when (cur) {
                is UnknownHostException -> return "Error de conexión"
                is SocketTimeoutException -> return "Error de conexión (tiempo de espera)"
                is ConnectException -> return "Error de conexión"
                is SSLException -> return "Error de conexión SSL/TLS"
            }
            cur = cur.cause
        }

        val raw = t.message?.lowercase().orEmpty()
        return when {
            raw.contains("timeout") || raw.contains("timed out") -> "Error de conexión (tiempo de espera)"
            raw.contains("ssl") || raw.contains("tls") -> "Error de conexión SSL/TLS"
            else -> "Error de conexión"
        }
    }

    private fun validateSecurityConstraints(config: VpnConfig): Pair<String, VpnState>? {
        if (config.sshHost.isBlank()) {
            return "Configura o elige un servidor primero" to VpnState.ERROR
        }
        if (config.expiryDateMillis > 0L && System.currentTimeMillis() > config.expiryDateMillis) {
            val fmt = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
            return ("Cuenta/servidor vencido el ${fmt.format(Date(config.expiryDateMillis))}. ¡Es hora de renovar!") to VpnState.AUTH_ERROR
        }
        if (config.blockRoot && SecurityAndDeviceHelper.isDeviceRooted()) {
            return "Conexión bloqueada: dispositivo con Root detectado" to VpnState.ERROR
        }
        if (config.lockedHwid.isNotBlank()) {
            val myHwid = SecurityAndDeviceHelper.getDeviceHwid(this)
            if (!config.lockedHwid.equals(myHwid, ignoreCase = true)) {
                return "Archivo restringido a otro dispositivo (HWID no coincide)" to VpnState.AUTH_ERROR
            }
        }
        if (config.mobileDataOnly && !SecurityAndDeviceHelper.isUsingMobileData(this)) {
            return "Este servidor solo permite Datos Móviles (apaga el Wi-Fi)" to VpnState.ERROR
        }
        return null
    }

    private fun startEngine(initialConfig: VpnConfig) {
        engineJob?.cancel()
        engineJob = serviceScope.launch {
            var attempt = 0
            var quickDrops = 0
            var methodIndex = 0
            var consecutiveSweepFailures = 0
            var lastFingerprint = ""

            while (isActive && shouldRun) {
                val cfg = ConfigStore.loadConfig(this@HcYoniVpnService).takeIf { it.sshHost.isNotBlank() }
                    ?: initialConfig
                val currentFp = buildConfigFingerprint(cfg)
                if (currentFp != lastFingerprint) {
                    methodIndex = 0
                    quickDrops = 0
                    consecutiveSweepFailures = 0
                    lastFingerprint = currentFp
                }
                runningConfigFingerprint = currentFp
                VpnStateBus.updateConnectionMeta(cfg.selectedPanelServerId, cfg.profileName)

                val secError = validateSecurityConstraints(cfg)
                if (secError != null) {
                    VpnStateBus.log("Seguridad", secError.first, LogLevel.ERROR)
                    stopWithError(secError.first, secError.second)
                    break
                }

                val methods = cfg.allMethods()
                if (methods.isEmpty()) {
                    stopWithError("Configura o elige un servidor primero", VpnState.ERROR)
                    break
                }
                if (methodIndex >= methods.size) methodIndex = 0

                val currentMethod = methods[methodIndex]
                val effectiveCfg = cfg.applyMethod(currentMethod)
                val hasMultiMethods = methods.size > 1
                val methodLabel = currentMethod.label.ifBlank { "Método ${methodIndex + 1}" }
                val methodSuffix = if (hasMultiMethods) " • $methodLabel (${methodIndex + 1}/${methods.size})" else ""

                attempt++
                val serverLabel = visibleServerLabel(effectiveCfg)
                val stateLabel = if (attempt == 1) VpnState.CONNECTING else VpnState.RECONNECTING
                val statusText = if (attempt == 1) {
                    "Conectando a $serverLabel$methodSuffix..."
                } else {
                    "Reconectando$methodSuffix (intento #$attempt)..."
                }
                VpnStateBus.updateState(stateLabel, statusText)
                updateNotification(statusText)

                if (hasMultiMethods) {
                    VpnStateBus.log("VPN", "Iniciando $methodLabel (${methodIndex + 1}/${methods.size})...", LogLevel.INFO)
                }

                try {
                    val sessionDurationMs = runSingleSession(
                        config = effectiveCfg,
                        activeMethodTag = if (hasMultiMethods) methodLabel else ""
                    )
                    if (!shouldRun) break

                    if (sessionDurationMs >= 10_000L) {
                        quickDrops = 0
                        consecutiveSweepFailures = 0
                    } else {
                        quickDrops++
                        if (hasMultiMethods) {
                            methodIndex = (methodIndex + 1) % methods.size
                        }
                    }

                    if (sshManager.lastHintIndicatesExpired()) {
                        val expiredMsg = "Tu cuenta está vencida en el servidor. ¡Es hora de renovar!"
                        VpnStateBus.log("Cuenta", "❌ $expiredMsg", LogLevel.ERROR)
                        stopWithError(expiredMsg, VpnState.AUTH_ERROR)
                        break
                    }

                    val maxQuickDrops = maxOf(2, methods.size * 2)
                    if (quickDrops >= maxQuickDrops) {
                        val dropMsg = "El servidor cerró la conexión al instante: tu cuenta puede estar vencida (¡es hora de renovar!) o superó el límite de conexiones."
                        VpnStateBus.log("Cuenta", "⚠️ $dropMsg", LogLevel.ERROR)
                        stopWithError("Cuenta vencida o límite superado • ¡Renueva tu acceso!", VpnState.AUTH_ERROR)
                        break
                    }

                    if (!cfg.autoReconnect) break
                    if (hasMultiMethods) {
                        val nextLabel = methods[methodIndex].label.ifBlank { "Método ${methodIndex + 1}" }
                        VpnStateBus.log("VPN", "Sesión interrumpida; cambiando automáticamente a $nextLabel...", LogLevel.WARN)
                        delay(350L)
                    } else {
                        VpnStateBus.log("VPN", "Conexión interrumpida; reintentando en 2s...", LogLevel.WARN)
                        delay(2_000L)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (authEx: SshAuthException) {
                    teardownPipeline()
                    val msg = authEx.message ?: "Error de usuario o contraseña"
                    stopWithError(msg, VpnState.AUTH_ERROR)
                    break
                } catch (t: Throwable) {
                    teardownPipeline()
                    val nestedAuth = findSshAuthException(t)
                    if (nestedAuth != null) {
                        val msg = nestedAuth.message ?: "Tu acceso o cuenta venció. ¡Es hora de renovar!"
                        VpnStateBus.log("Cuenta", "❌ $msg", LogLevel.ERROR)
                        stopWithError(msg, VpnState.AUTH_ERROR)
                        break
                    }

                    val errMsg = sanitizeTunnelError(effectiveCfg, t)
                    VpnStateBus.log(
                        "VPN",
                        if (hasMultiMethods) "$methodLabel falló: $errMsg" else errMsg,
                        LogLevel.ERROR
                    )

                    if (!shouldRun) break

                    if (hasMultiMethods) {
                        consecutiveSweepFailures++
                        methodIndex = (methodIndex + 1) % methods.size
                        val nextLabel = methods[methodIndex].label.ifBlank { "Método ${methodIndex + 1}" }

                        if (consecutiveSweepFailures % methods.size != 0) {
                            VpnStateBus.log("VPN", "Failover instantáneo → probando $nextLabel", LogLevel.INFO)
                            VpnStateBus.updateState(VpnState.RECONNECTING, "Failover automático → $nextLabel...")
                            updateNotification("Cambiando a $nextLabel...")
                            delay(150L)
                        } else {
                            if (!cfg.autoReconnect) {
                                stopWithError(errMsg, VpnState.SERVER_ERROR)
                                break
                            }
                            VpnStateBus.updateState(VpnState.RECONNECTING, "Reintentando en 2.5s: $errMsg")
                            updateNotification("Reconectando en 2.5s...")
                            delay(2_500L)
                        }
                    } else {
                        if (!cfg.autoReconnect) {
                            stopWithError(errMsg, VpnState.ERROR)
                            break
                        }
                        VpnStateBus.updateState(VpnState.RECONNECTING, "Reintentando: $errMsg")
                        updateNotification("Reconectando en 2.5s...")
                        delay(2_500L)
                    }
                }
            }
        }
    }

    private suspend fun runSingleSession(
        config: VpnConfig,
        activeMethodTag: String = ""
    ): Long {
        teardownPipeline()

        val protector: (Socket) -> Unit = { socket ->
            protect(socket)
            try {
                socket.tcpNoDelay = true
                socket.trafficClass = 0x10
                socket.sendBufferSize = 262_144
                socket.receiveBufferSize = 524_288
            } catch (_: Exception) {
            }
            try {
                underlyingNetwork?.bindSocket(socket)
            } catch (_: Exception) {
            }
        }

        val myHwid = SecurityAndDeviceHelper.getDeviceHwid(this)
        sshManager.connect(config, myHwid, protector)

        val socks = LocalSocks5Server(
            sessionProvider = { sshManager.session },
            dnsPrimary = config.dnsServer,
            dnsSecondary = config.secondaryDns,
            useCustomDns = config.useCustomDns,
            enableIpv6 = config.enableIpv6,
            udpgwEnabled = config.udpgwEnabled,
            udpgwPort = config.udpgwPort,
            hideServerDetails = config.lockServerAndProxy || config.usePanelMode,
            onLog = { msg, level -> VpnStateBus.log("SOCKS5", msg, level) }
        )
        val socksPort = socks.start()
        socksServer = socks
        VpnStateBus.log(
            "SOCKS5",
            "Proxy rápido activo (UDPGW Juegos/Cámaras: ${if (config.udpgwEnabled) config.udpgwPort else "Desactivado"})",
            LogLevel.INFO
        )

        applyWifiShareState(config)

        val tun = establishTunInterface(config)
        tunInterface = tun

        val hevLogFile = File(filesDir, "hev.log")
        try {
            if (hevLogFile.exists()) hevLogFile.delete()
        } catch (_: Exception) {
        }

        val yamlFile = writeHevConfigFile(socksPort, config, hevLogFile.absolutePath)
        val started = TProxyService.TProxyStartService(yamlFile.absolutePath, tun.fd)
        if (!started) {
            throw IllegalStateException("No se pudo iniciar el núcleo nativo hev-socks5-tunnel")
        }

        var nativeUp = false
        for (i in 0 until 45) {
            if (TProxyService.TProxyIsRunning()) {
                nativeUp = true
                break
            }
            delay(25)
        }
        if (!nativeUp) {
            val errDetail = if (hevLogFile.exists()) hevLogFile.readText().trim().takeLast(250) else ""
            throw IllegalStateException(
                if (errDetail.isNotEmpty()) "Error núcleo TUN: $errDetail"
                else "El núcleo TUN se cerró al iniciar"
            )
        }

        val connectedAt = System.currentTimeMillis()
        val label = visibleServerLabel(config)
        val methodBadge = if (activeMethodTag.isNotBlank()) " [$activeMethodTag]" else ""
        val gamingActive = config.gamingModeOnly && config.gamingAllowedApps.isNotEmpty()
        VpnStateBus.updateConnectionMeta(config.selectedPanelServerId, config.profileName)
        VpnStateBus.updateState(
            VpnState.CONNECTED,
            if (gamingActive) "Conectado (Gaming Exclusivo) • $label$methodBadge" else "Conectado • $label$methodBadge"
        )
        VpnStateBus.log(
            "VPN",
            if (gamingActive) {
                "Túnel activo$methodBadge en MODO GAMING (${config.gamingAllowedApps.size} app(s) exclusivas)"
            } else {
                "Túnel TUN activo$methodBadge — Máxima velocidad y red local libre para cámaras"
            },
            LogLevel.SUCCESS
        )
        updateNotification("Conectado (0h 00m) • $label$methodBadge")

        startStatsLoop(socks, connectedAt)

        while (shouldRun && sshManager.isConnected() && TProxyService.TProxyIsRunning()) {
            delay(1_200)
        }

        val durationMs = (System.currentTimeMillis() - connectedAt).coerceAtLeast(0L)
        if (shouldRun) {
            val sshAlive = sshManager.isConnected()
            val tunAlive = try {
                TProxyService.TProxyIsRunning()
            } catch (_: Throwable) {
                false
            }
            VpnStateBus.log("VPN", "Sesión interrumpida (SSH=$sshAlive, TUN=$tunAlive)", LogLevel.WARN)
        }

        statsJob?.cancel()
        teardownPipeline()
        return durationMs
    }

    private fun applyWifiShareState(config: VpnConfig) {
        try {
            wifiShareServer?.stop()
        } catch (_: Exception) {
        }
        wifiShareServer = null

        val socks = socksServer ?: return
        if (!sshManager.isConnected()) return

        if (!config.wifiShareEnabled) return
        if (!config.allowWifiShare) {
            VpnStateBus.log("Pasar Wi-Fi", "Deshabilitado: el creador del servidor bloqueó compartir Wi-Fi", LogLevel.WARN)
            return
        }

        try {
            val share = WifiShareProxyServer(
                sessionProvider = { sshManager.session },
                listenPort = config.wifiSharePort,
                onBytesTx = { socks.txBytes.addAndGet(it) },
                onBytesRx = { socks.rxBytes.addAndGet(it) }
            )
            val boundPort = share.start()
            wifiShareServer = share
            val lanIp = WifiShareProxyServer.detectHotspotIpAddress()
            VpnStateBus.log("Pasar Wi-Fi", "Proxy Wi-Fi activo en $lanIp:$boundPort", LogLevel.SUCCESS)
        } catch (e: Exception) {
            VpnStateBus.log("Pasar Wi-Fi", "No se pudo abrir proxy Wi-Fi: ${e.message}", LogLevel.WARN)
        }
    }

    private fun establishTunInterface(config: VpnConfig): ParcelFileDescriptor {
        val primaryDns = if (config.useCustomDns) config.dnsServer.ifBlank { "1.1.1.1" } else "1.1.1.1"
        val secondaryDns = if (config.useCustomDns) config.secondaryDns else "8.8.8.8"

        val builder = Builder()
            .setSession(getString(R.string.app_name))
            .setMtu(1420)
            .addAddress("198.18.0.1", 32)
            .addDnsServer(primaryDns)

        configureInternetOnlyRoutesExcludingLan(builder)

        if (secondaryDns.isNotBlank() && secondaryDns != primaryDns) {
            builder.addDnsServer(secondaryDns)
        }

        if (config.enableIpv6) {
            builder.addAddress("fc00::1", 128)
            builder.addRoute("::", 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                try {
                    builder.excludeRoute(IpPrefix(InetAddress.getByName("fe80::"), 10))
                    builder.excludeRoute(IpPrefix(InetAddress.getByName("ff00::"), 8))
                } catch (_: Exception) {
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        underlyingNetwork?.let { net ->
            try {
                builder.setUnderlyingNetworks(arrayOf(net))
            } catch (_: Exception) {
            }
        }

        if (config.gamingModeOnly && config.gamingAllowedApps.isNotEmpty()) {
            for (pkg in config.gamingAllowedApps) {
                if (pkg != packageName) {
                    try {
                        builder.addAllowedApplication(pkg)
                    } catch (_: Exception) {
                    }
                }
            }
        } else {
            for (pkg in config.excludedApps) {
                if (pkg != packageName) {
                    try {
                        builder.addDisallowedApplication(pkg)
                    } catch (_: Exception) {
                    }
                }
            }
        }

        return builder.establish()
            ?: throw IllegalStateException("Android denegó la creación de la interfaz TUN")
    }

    private fun configureInternetOnlyRoutesExcludingLan(builder: Builder) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            builder.addRoute("0.0.0.0", 0)
            val localExclusions = listOf(
                "0.0.0.0" to 8,
                "10.0.0.0" to 8,
                "127.0.0.0" to 8,
                "169.254.0.0" to 16,
                "172.16.0.0" to 12,
                "192.168.0.0" to 16,
                "224.0.0.0" to 4,
                "240.0.0.0" to 4
            )
            for ((ip, prefix) in localExclusions) {
                try {
                    builder.excludeRoute(IpPrefix(InetAddress.getByName(ip), prefix))
                } catch (_: Exception) {
                }
            }
            return
        }

        // Android 8-12: rutear todo Internet público y dejar libre LAN local (cámaras, NVR, Chromecast)
        val publicIpv4Routes = listOf(
            "1.0.0.0" to 8, "2.0.0.0" to 7, "4.0.0.0" to 6, "8.0.0.0" to 7,
            "11.0.0.0" to 8, "12.0.0.0" to 6, "16.0.0.0" to 4, "32.0.0.0" to 3,
            "64.0.0.0" to 3, "96.0.0.0" to 4, "112.0.0.0" to 5, "120.0.0.0" to 6,
            "124.0.0.0" to 7, "126.0.0.0" to 8,
            "128.0.0.0" to 3, "160.0.0.0" to 5, "168.0.0.0" to 8,
            "169.0.0.0" to 9, "169.128.0.0" to 10, "169.192.0.0" to 11,
            "169.224.0.0" to 12, "169.240.0.0" to 13, "169.248.0.0" to 14,
            "169.252.0.0" to 15, "169.255.0.0" to 16,
            "170.0.0.0" to 7, "172.0.0.0" to 12,
            "172.32.0.0" to 11, "172.64.0.0" to 10, "172.128.0.0" to 9,
            "173.0.0.0" to 8, "174.0.0.0" to 7, "176.0.0.0" to 4,
            "192.0.0.0" to 9, "192.128.0.0" to 11, "192.160.0.0" to 13,
            "192.169.0.0" to 16, "192.170.0.0" to 15, "192.172.0.0" to 14,
            "192.176.0.0" to 12, "192.192.0.0" to 10,
            "193.0.0.0" to 8, "194.0.0.0" to 7, "196.0.0.0" to 6,
            "200.0.0.0" to 5, "208.0.0.0" to 4
        )
        for ((ip, prefix) in publicIpv4Routes) {
            try {
                builder.addRoute(ip, prefix)
            } catch (_: Exception) {
            }
        }
    }

    private fun writeHevConfigFile(socksPort: Int, config: VpnConfig, logPath: String): File {
        val sb = StringBuilder()
        sb.append("tunnel:\n")
        sb.append("  mtu: 1420\n")
        sb.append("  ipv4: 198.18.0.1\n")
        if (config.enableIpv6) {
            sb.append("  ipv6: 'fc00::1'\n")
        }
        sb.append("socks5:\n")
        sb.append("  port: ").append(socksPort).append('\n')
        sb.append("  address: 127.0.0.1\n")
        sb.append("  udp: 'udp'\n")
        sb.append("misc:\n")
        sb.append("  task-stack-size: 86016\n")
        sb.append("  tcp-buffer-size: 131072\n")
        sb.append("  udp-recv-buffer-size: 1048576\n")
        sb.append("  udp-copy-buffer-nums: 64\n")
        sb.append("  max-session-count: 2048\n")
        sb.append("  connect-timeout: 8000\n")
        sb.append("  tcp-read-write-timeout: 300000\n")
        sb.append("  udp-read-write-timeout: 60000\n")
        sb.append("  log-file: '").append(logPath).append("'\n")
        sb.append("  log-level: warn\n")

        val file = File(filesDir, "hev-socks5-tunnel.yaml")
        file.writeText(sb.toString())
        return file
    }

    private fun startStatsLoop(socks: LocalSocks5Server, connectedSinceMs: Long) {
        statsJob?.cancel()
        statsJob = serviceScope.launch {
            var lastTx = 0L
            var lastRx = 0L
            var tick = 0
            while (isActive && shouldRun) {
                tick++
                val uiVisible = VpnStateBus.isUiVisible(this@HcYoniVpnService)
                val tx = socks.txBytes.get()
                val rx = socks.rxBytes.get()
                val stepMs = if (uiVisible) 1_000L else 2_000L
                val txRate = ((tx - lastTx) * 1_000L / stepMs).coerceAtLeast(0L)
                val rxRate = ((rx - lastRx) * 1_000L / stepMs).coerceAtLeast(0L)
                lastTx = tx
                lastRx = rx

                val shouldBroadcast = uiVisible || (tick % 15 == 0)
                VpnStateBus.updateStats(
                    TrafficStats(
                        txBytes = tx,
                        rxBytes = rx,
                        txRateBps = txRate,
                        rxRateBps = rxRate,
                        connectedSinceMs = connectedSinceMs
                    ),
                    persistAndBroadcast = shouldBroadcast
                )

                val shouldUpdateNotif = if (uiVisible) {
                    tick % 2 == 0
                } else {
                    (txRate + rxRate > 0L && tick % 5 == 0) || (tick % 15 == 0)
                }
                if (shouldUpdateNotif) {
                    val elapsedSec = ((System.currentTimeMillis() - connectedSinceMs) / 1000L).coerceAtLeast(0L)
                    val hrs = elapsedSec / 3600L
                    val mins = (elapsedSec % 3600L) / 60L
                    updateNotification(
                        String.format(
                            Locale.US,
                            "Conectado (%dh %02dm) • ↓ %s  ↑ %s",
                            hrs,
                            mins,
                            formatRate(rxRate),
                            formatRate(txRate)
                        )
                    )
                }
                delay(stepMs)
            }
        }
    }

    private fun stopWithError(errorMessage: String, errorState: VpnState = VpnState.ERROR) {
        shouldRun = false
        runningConfigFingerprint = ""
        ConfigStore.setLastConnected(this, false)
        VpnWatchdogReceiver.cancelWatchdog(this)
        backgroundPanelSyncJob?.cancel()
        engineJob?.cancel()
        statsJob?.cancel()
        teardownPipeline()
        releaseLocks()
        VpnStateBus.resetStats()
        VpnStateBus.updateState(errorState, errorMessage)
        stopForegroundAndSelf()
    }

    private fun stopVpnCompletely(userInitiated: Boolean) {
        shouldRun = false
        runningConfigFingerprint = ""
        if (userInitiated) {
            ConfigStore.setLastConnected(this, false)
            VpnWatchdogReceiver.cancelWatchdog(this)
        }
        backgroundPanelSyncJob?.cancel()
        engineJob?.cancel()
        statsJob?.cancel()
        teardownPipeline()
        releaseLocks()
        VpnStateBus.resetStats()
        VpnStateBus.updateState(VpnState.DISCONNECTED, "Desconectado")
        VpnStateBus.log("VPN", "Túnel desconectado correctamente", LogLevel.INFO)
        stopForegroundAndSelf()
    }

    private fun stopForegroundAndSelf() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun teardownPipeline() {
        try {
            if (TProxyService.TProxyIsRunning()) {
                TProxyService.TProxyStopService()
            }
        } catch (_: Throwable) {
        }
        try {
            wifiShareServer?.stop()
        } catch (_: Exception) {
        }
        wifiShareServer = null

        try {
            tunInterface?.close()
        } catch (_: Exception) {
        }
        tunInterface = null

        try {
            socksServer?.stop()
        } catch (_: Exception) {
        }
        socksServer = null

        sshManager.disconnect()
    }

    private fun registerNetworkTracking() {
        if (networkCallbackRegistered) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        underlyingNetwork = cm.allNetworks.firstOrNull { net ->
            val caps = cm.getNetworkCapabilities(net)
            caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        try {
            cm.registerNetworkCallback(request, networkCallback)
            networkCallbackRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterNetworkTracking() {
        if (!networkCallbackRegistered) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        try {
            cm.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {
        }
        networkCallbackRegistered = false
    }

    private fun acquireLocks() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HCYoni::TunnelWakeLock")
                    .apply { setReferenceCounted(false) }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire()
            }
        } catch (_: Exception) {
        }

        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "HCYoni::WifiLock")
                    .apply { setReferenceCounted(false) }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.vpn_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.vpn_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun startForegroundCompat(notification: Notification) {
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
    }

    private fun updateNotification(contentText: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(contentText))
    }

    private fun buildNotification(contentText: String): Notification {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val contentPi = PendingIntent.getActivity(
            this,
            0,
            launchIntent ?: Intent(),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val disconnectIntent = Intent(this, HcYoniVpnService::class.java).apply {
            action = ACTION_DISCONNECT
        }
        val disconnectPi = PendingIntent.getService(
            this,
            1,
            disconnectIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vpn_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setContentIntent(contentPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, getString(R.string.notif_disconnect), disconnectPi)
            .build()
    }

    private fun formatRate(bps: Long): String {
        return when {
            bps < 1024 -> "$bps B/s"
            bps < 1024 * 1024 -> String.format(Locale.US, "%.1f KB/s", bps / 1024.0)
            else -> String.format(Locale.US, "%.2f MB/s", bps / (1024.0 * 1024.0))
        }
    }

    companion object {
        const val ACTION_CONNECT = "com.hcyoni.vpn.ACTION_CONNECT"
        const val ACTION_DISCONNECT = "com.hcyoni.vpn.ACTION_DISCONNECT"
        const val ACTION_REFRESH_WIFI_SHARE = "com.hcyoni.vpn.ACTION_REFRESH_WIFI_SHARE"
        const val ACTION_RECONNECT_TUN = "com.hcyoni.vpn.ACTION_RECONNECT_TUN"
        const val ACTION_SWITCH_SERVER = "com.hcyoni.vpn.ACTION_SWITCH_SERVER"
        const val EXTRA_CONFIG_JSON = "extra_config_json"
        private const val CHANNEL_ID = "hc_yoni_vpn_channel"
        private const val NOTIFICATION_ID = 1001
    }
}
