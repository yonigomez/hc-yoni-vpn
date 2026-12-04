package com.hcyoni.vpn.vpn

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.net.wifi.WifiManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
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
import com.hcyoni.vpn.ssh.ProxyRejectedException
import com.hcyoni.vpn.ssh.SshAuthException
import com.hcyoni.vpn.ssh.SshHostKeyException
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class HcYoniVpnService : VpnService() {

    private data class TransportInfo(
        val isEthernet: Boolean,
        val isWifi: Boolean,
        val isCellular: Boolean,
        val hasInternet: Boolean
    ) {
        val priority: Int
            get() = when {
                isEthernet -> 3
                isWifi -> 2
                isCellular -> 1
                else -> 0
            }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sshManager = SshTunnelManager()
    private val engineControlLock = Any()
    private val sessionSeq = AtomicLong(0L)

    private val trackedNetworks = ConcurrentHashMap<Network, TransportInfo>()
    private val networkSignalChannel = Channel<Unit>(Channel.CONFLATED)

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
    private var currentMobileDataOnly = false

    @Volatile
    private var runningConfigFingerprint = ""

    @Volatile
    private var underlyingNetwork: Network? = null

    @Volatile
    private var sessionNetwork: Network? = null

    @Volatile
    private var lastSetUnderlyingNetwork: Network? = null

    private var networkCallbackRegistered = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val caps = cm?.getNetworkCapabilities(network)
            if (caps == null || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                trackedNetworks[network] = buildTransportInfo(caps)
                val best = pickBestNetwork(currentMobileDataOnly)
                updateUnderlyingNetwork(best)
                networkSignalChannel.trySend(Unit)
            }
        }

        override fun onLost(network: Network) {
            trackedNetworks.remove(network)
            val best = pickBestNetwork(currentMobileDataOnly)
            updateUnderlyingNetwork(best)

            val activeSessionNet = sessionNetwork
            if (shouldRun && activeSessionNet != null && activeSessionNet == network) {
                sessionNetwork = null
                VpnStateBus.log(
                    "Red",
                    if (best != null) "Cambio de red detectado; reconectando al instante..."
                    else "Señal de red perdida; esperando señal...",
                    LogLevel.WARN
                )
                serviceScope.launch {
                    sshManager.disconnect()
                }
            }
            networkSignalChannel.trySend(Unit)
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

        if (intent == null && !ConfigStore.wasLastConnected(this)) {
            VpnWatchdogReceiver.cancelWatchdog(this)
            cancelQuickReviveCheck()
            stopForegroundAndSelf()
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
        currentMobileDataOnly = config.mobileDataOnly

        synchronized(engineControlLock) {
            if (intent?.action == ACTION_RECONNECT_TUN || intent?.action == ACTION_SWITCH_SERVER) {
                val validationError = validateSecurityConstraints(config)
                if (validationError != null) {
                    VpnStateBus.log("Seguridad", validationError, LogLevel.ERROR)
                    stopWithError(VpnState.SERVER_ERROR, validationError)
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
                restartEngineLocked(config)
                startBackgroundPanelSyncLoop()
                return START_STICKY
            }

            val validationError = validateSecurityConstraints(config)
            if (validationError != null) {
                VpnStateBus.log("Seguridad", validationError, LogLevel.ERROR)
                stopWithError(VpnState.SERVER_ERROR, validationError)
                return START_NOT_STICKY
            }

            val newFingerprint = buildConfigFingerprint(config)
            val serverChangedWhileRunning = shouldRun && engineJob?.isActive == true &&
                newFingerprint != runningConfigFingerprint

            if (!shouldRun || engineJob?.isActive != true || serverChangedWhileRunning) {
                shouldRun = true
                runningConfigFingerprint = newFingerprint
                ConfigStore.setLastConnected(this, true)
                VpnWatchdogReceiver.scheduleWatchdog(this)
                acquireLocks()
                restartEngineLocked(config)
                startBackgroundPanelSyncLoop()
            }
        }
        return START_STICKY
    }

    private fun restartEngineLocked(config: VpnConfig) {
        val mySeq = sessionSeq.incrementAndGet()
        engineJob?.cancel()
        statsJob?.cancel()
        teardownPipeline()
        runningConfigFingerprint = buildConfigFingerprint(config)
        VpnStateBus.updateConnectionMeta(config.selectedPanelServerId, config.profileName)
        startEngine(config, mySeq)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (shouldRun) {
            VpnWatchdogReceiver.scheduleWatchdog(this)
            scheduleQuickReviveCheck()
            VpnStateBus.log("VPN", "App cerrada de recientes; túnel y Watchdog activos", LogLevel.INFO)
        }
    }

    override fun onRevoke() {
        VpnStateBus.log("VPN", "Permiso VPN revocado por el sistema o usuario", LogLevel.WARN)
        stopVpnCompletely(userInitiated = true)
        super.onRevoke()
    }

    override fun onDestroy() {
        val shouldReviveByWatchdog = ConfigStore.wasLastConnected(this)
        shouldRun = false
        sessionSeq.incrementAndGet()
        backgroundPanelSyncJob?.cancel()
        unregisterNetworkTracking()
        teardownPipeline()
        releaseLocks()
        if (!VpnStateBus.state.value.isErrorState()) {
            VpnStateBus.resetStats()
            VpnStateBus.updateState(VpnState.DISCONNECTED, "Desconectado")
        }
        if (shouldReviveByWatchdog) {
            VpnWatchdogReceiver.scheduleWatchdog(this)
            scheduleQuickReviveCheck()
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startBackgroundPanelSyncLoop() {
        if (backgroundPanelSyncJob?.isActive == true) return
        backgroundPanelSyncJob = serviceScope.launch {
            while (isActive && shouldRun) {
                delay(30_000L)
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
                    currentMobileDataOnly = resolved.mobileDataOnly
                    val newFp = buildConfigFingerprint(resolved)
                    synchronized(engineControlLock) {
                        if (newFp != runningConfigFingerprint && shouldRun) {
                            // Si el servidor del Panel fue actualizado por el admin, renovar TOFU
                            ConfigStore.clearKnownSshHosts(this@HcYoniVpnService)
                            restartEngineLocked(resolved)
                        }
                    }
                }
            }
        }
    }

    private fun buildConfigFingerprint(config: VpnConfig): String {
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

    private fun validateSecurityConstraints(config: VpnConfig): String? {
        if (config.sshHost.isBlank()) {
            return "Configura o elige un servidor primero"
        }
        if (config.expiryDateMillis > 0L && System.currentTimeMillis() > config.expiryDateMillis) {
            val fmt = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
            return "Cuenta/servidor vencido el ${fmt.format(Date(config.expiryDateMillis))}. ¡Es hora de renovar!"
        }
        if (config.blockRoot && SecurityAndDeviceHelper.isDeviceRooted()) {
            return "Conexión bloqueada: dispositivo con Root detectado"
        }
        if (config.lockedHwid.isNotBlank()) {
            val myHwid = SecurityAndDeviceHelper.getDeviceHwid(this)
            if (!config.lockedHwid.equals(myHwid, ignoreCase = true)) {
                return "Archivo restringido a otro dispositivo (HWID no coincide)"
            }
        }
        if (config.mobileDataOnly && isWifiConnectedNow()) {
            return "Este servidor solo permite Datos Móviles (apaga el Wi-Fi)"
        }
        return null
    }

    private fun startEngine(initialConfig: VpnConfig, mySeq: Long) {
        engineJob = serviceScope.launch {
            var attempt = 0
            var consecutiveFailures = 0

            while (isActive && shouldRun && sessionSeq.get() == mySeq) {
                val cfg = ConfigStore.loadConfig(this@HcYoniVpnService).takeIf { it.sshHost.isNotBlank() }
                    ?: initialConfig
                currentMobileDataOnly = cfg.mobileDataOnly
                runningConfigFingerprint = buildConfigFingerprint(cfg)
                VpnStateBus.updateConnectionMeta(cfg.selectedPanelServerId, cfg.profileName)

                val secError = validateSecurityConstraints(cfg)
                if (secError != null) {
                    VpnStateBus.log("Seguridad", secError, LogLevel.ERROR)
                    stopWithError(VpnState.SERVER_ERROR, secError)
                    break
                }

                if (!hasUsablePhysicalNetwork(cfg)) {
                    consecutiveFailures = 0
                    val waitMsg = if (cfg.mobileDataOnly) {
                        "Esperando señal de datos móviles..."
                    } else {
                        "Esperando señal de red..."
                    }
                    VpnStateBus.updateState(VpnState.RECONNECTING, waitMsg)
                    updateNotification(waitMsg)
                    VpnStateBus.log("Red", "$waitMsg (reconexión automática lista)", LogLevel.WARN)
                    waitForNetworkAvailable(cfg)
                    if (!isActive || !shouldRun || sessionSeq.get() != mySeq) break
                    delay(250)
                    continue
                }

                attempt++
                val serverLabel = visibleServerLabel(cfg)
                val stateLabel = if (attempt == 1) VpnState.CONNECTING else VpnState.RECONNECTING
                val statusText = if (attempt == 1) {
                    "Conectando a $serverLabel..."
                } else {
                    "Recuperando conexión (intento #$attempt)..."
                }
                VpnStateBus.updateState(stateLabel, statusText)
                updateNotification(statusText)

                try {
                    val sessionDurationMs = runSingleSession(cfg, mySeq)
                    if (!shouldRun || sessionSeq.get() != mySeq) break

                    if (sshManager.lastHintIndicatesExpired()) {
                        val expiredMsg = "Tu cuenta está vencida en el servidor. ¡Es hora de renovar!"
                        VpnStateBus.log("Cuenta", "❌ $expiredMsg", LogLevel.ERROR)
                        stopWithError(VpnState.AUTH_ERROR, expiredMsg)
                        break
                    }

                    if (!cfg.autoReconnect) {
                        stopVpnCompletely(userInitiated = true)
                        break
                    }

                    if (sessionDurationMs >= 15_000L) {
                        consecutiveFailures = 0
                    } else {
                        consecutiveFailures++
                    }

                    if (!hasUsablePhysicalNetwork(cfg)) {
                        consecutiveFailures = 0
                        continue
                    }

                    val pauseMs = when {
                        consecutiveFailures <= 1 -> 500L
                        consecutiveFailures == 2 -> 1_500L
                        consecutiveFailures == 3 -> 3_000L
                        else -> 5_000L
                    }
                    VpnStateBus.log("VPN", "Conexión interrumpida; recuperando sesión...", LogLevel.WARN)
                    waitOrNetworkSignal(pauseMs)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (authEx: SshAuthException) {
                    teardownPipeline()
                    if (sessionSeq.get() != mySeq) break
                    val msg = authEx.message ?: "Error de usuario o contraseña"
                    stopWithError(VpnState.AUTH_ERROR, msg)
                    break
                } catch (hostEx: SshHostKeyException) {
                    teardownPipeline()
                    if (sessionSeq.get() != mySeq) break
                    stopWithError(VpnState.SERVER_ERROR, hostEx.message ?: "Clave SSH del servidor modificada")
                    break
                } catch (proxyEx: ProxyRejectedException) {
                    teardownPipeline()
                    if (sessionSeq.get() != mySeq) break
                    val errMsg = proxyEx.message ?: "El servidor rechazó la conexión"
                    VpnStateBus.log("Servidor", errMsg, LogLevel.ERROR)
                    val permanentHttpReject = proxyEx.statusCode in listOf(400, 403, 407, 530)
                    consecutiveFailures++
                    if (!cfg.autoReconnect || (permanentHttpReject && consecutiveFailures >= 3)) {
                        stopWithError(VpnState.SERVER_ERROR, errMsg)
                        break
                    }
                    VpnStateBus.updateState(VpnState.RECONNECTING, "Error del servidor • Reintentando...")
                    updateNotification("Error del servidor • Reintentando...")
                    waitOrNetworkSignal(3_000L)
                } catch (t: Throwable) {
                    teardownPipeline()
                    if (sessionSeq.get() != mySeq) break
                    val errMsg = t.message ?: "Error de conexión"
                    VpnStateBus.log("VPN", errMsg, LogLevel.ERROR)

                    if (!shouldRun) break
                    if (!cfg.autoReconnect) {
                        stopWithError(VpnState.SERVER_ERROR, errMsg)
                        break
                    }

                    if (!hasUsablePhysicalNetwork(cfg)) {
                        consecutiveFailures = 0
                        continue
                    }

                    consecutiveFailures++
                    val retryDelayMs = when (consecutiveFailures) {
                        1 -> 1_000L
                        2 -> 2_500L
                        3 -> 4_000L
                        else -> 6_000L
                    }
                    VpnStateBus.updateState(VpnState.RECONNECTING, "Recuperando: $errMsg")
                    updateNotification("Recuperando conexión...")
                    waitOrNetworkSignal(retryDelayMs)
                }
            }
        }
    }

    private suspend fun runSingleSession(config: VpnConfig, mySeq: Long): Long {
        teardownPipeline()

        refreshTrackedNetworksSnapshot(config)
        sessionNetwork = underlyingNetwork

        val protector: (Socket) -> Unit = { socket ->
            protect(socket)
            try {
                socket.tcpNoDelay = true
                socket.trafficClass = 0x10
                socket.sendBufferSize = 131_072
                socket.receiveBufferSize = 262_144
            } catch (_: Exception) {
            }
            try {
                (sessionNetwork ?: underlyingNetwork)?.bindSocket(socket)
            } catch (_: Exception) {
            }
        }

        val myHwid = SecurityAndDeviceHelper.getDeviceHwid(this)
        val knownHosts = ConfigStore.getKnownSshHostsFile(this)
        sshManager.connect(config, myHwid, knownHosts, protector)
        if (!shouldRun || sessionSeq.get() != mySeq) {
            teardownPipeline()
            return 0L
        }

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
            "Proxy local activo (Juegos UDPGW: ${if (config.udpgwEnabled) config.udpgwPort else "Desactivado"})",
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
        for (i in 0 until 15) {
            if (TProxyService.TProxyIsRunning()) {
                nativeUp = true
                break
            }
            delay(100)
        }
        if (!nativeUp) {
            val errDetail = if (hevLogFile.exists()) hevLogFile.readText().trim().takeLast(250) else ""
            throw IllegalStateException(
                if (errDetail.isNotEmpty()) "Error núcleo TUN: $errDetail"
                else "El núcleo TUN se cerró al iniciar"
            )
        }

        val label = visibleServerLabel(config)
        VpnStateBus.updateConnectionMeta(config.selectedPanelServerId, config.profileName)
        VpnStateBus.updateState(VpnState.CONNECTING, "Verificando tráfico real • $label")
        updateNotification("Verificando tráfico • $label")

        var probeOk = socks.probeTunnelConnectivity()
        if (!probeOk && shouldRun && sessionSeq.get() == mySeq) {
            VpnStateBus.updateState(
                VpnState.CONNECTED_NO_TRAFFIC,
                "Conectado sin tráfico • Verificando salida..."
            )
            updateNotification("Conectado sin tráfico • $label")
            VpnStateBus.log(
                "Red",
                "Sin respuesta inicial de datos por el túnel; re-verificando...",
                LogLevel.WARN
            )
            delay(2_000)
            if (shouldRun && sessionSeq.get() == mySeq) {
                probeOk = socks.probeTunnelConnectivity()
            }
        }

        if (!shouldRun || sessionSeq.get() != mySeq) {
            teardownPipeline()
            return 0L
        }

        if (!probeOk) {
            VpnStateBus.log(
                "Servidor",
                "El túnel SSH conectó pero no pasa tráfico (revisa reenvío TCP en la VPS o DNS Privado)",
                LogLevel.ERROR
            )
            teardownPipeline()
            if (!config.autoReconnect) {
                throw IllegalStateException("Conectado sin tráfico de internet")
            }
            return 0L
        }

        val connectedAt = System.currentTimeMillis()
        val gamingActive = config.gamingModeOnly && config.gamingAllowedApps.isNotEmpty()
        VpnStateBus.updateState(
            VpnState.CONNECTED,
            if (gamingActive) "Conectado (Gaming Exclusivo) • $label" else "Conectado • $label"
        )
        VpnStateBus.log(
            "VPN",
            if (gamingActive) {
                "Túnel verificado en MODO GAMING (${config.gamingAllowedApps.size} app(s) exclusivas)"
            } else {
                "Túnel verificado y activo — Tráfico real confirmado"
            },
            LogLevel.SUCCESS
        )
        updateNotification("Conectado (0h 00m) • $label")

        startStatsLoop(socks, connectedAt)

        var prevRx = socks.rxBytes.get()
        var prevTxAtLastRx = socks.txBytes.get()
        var lastRxProgressMs = System.currentTimeMillis()
        var markedNoTraffic = false

        while (shouldRun && sessionSeq.get() == mySeq && sshManager.isConnected() && TProxyService.TProxyIsRunning()) {
            delay(1_000)
            val now = System.currentTimeMillis()
            val tx = socks.txBytes.get()
            val rx = socks.rxBytes.get()

            if (rx > prevRx) {
                prevRx = rx
                prevTxAtLastRx = tx
                lastRxProgressMs = now
                if (markedNoTraffic) {
                    markedNoTraffic = false
                    VpnStateBus.updateState(
                        VpnState.CONNECTED,
                        if (gamingActive) "Conectado (Gaming Exclusivo) • $label" else "Conectado • $label"
                    )
                    updateNotification("Conectado • $label")
                }
            } else if (tx > prevTxAtLastRx + 512L && (now - lastRxProgressMs) >= 12_000L) {
                markedNoTraffic = true
                VpnStateBus.updateState(
                    VpnState.CONNECTED_NO_TRAFFIC,
                    "Conectado sin tráfico • Verificando túnel..."
                )
                updateNotification("Sin tráfico • Verificando...")

                val sshOk = sshManager.sendKeepAliveProbe()
                val netOk = if (sshOk) socks.probeTunnelConnectivity() else false
                if (!shouldRun || sessionSeq.get() != mySeq) break

                if (sshOk && netOk) {
                    prevRx = socks.rxBytes.get()
                    prevTxAtLastRx = socks.txBytes.get()
                    lastRxProgressMs = System.currentTimeMillis()
                    markedNoTraffic = false
                    VpnStateBus.updateState(
                        VpnState.CONNECTED,
                        if (gamingActive) "Conectado (Gaming Exclusivo) • $label" else "Conectado • $label"
                    )
                } else {
                    VpnStateBus.log(
                        "Red",
                        "Túnel congelado sin tráfico de respuesta; recuperando sesión...",
                        LogLevel.WARN
                    )
                    break
                }
            }
        }

        val durationMs = (System.currentTimeMillis() - connectedAt).coerceAtLeast(0L)
        if (shouldRun && sessionSeq.get() == mySeq) {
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
            .addRoute("0.0.0.0", 0)
            .addDnsServer(primaryDns)

        if (secondaryDns.isNotBlank() && secondaryDns != primaryDns) {
            builder.addDnsServer(secondaryDns)
        }

        if (config.enableIpv6) {
            builder.addAddress("fc00::1", 128)
            builder.addRoute("::", 0)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        val netToUse = sessionNetwork ?: underlyingNetwork
        netToUse?.let { net ->
            try {
                builder.setUnderlyingNetworks(arrayOf(net))
                lastSetUnderlyingNetwork = net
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

    private fun isConstrainedRamDevice(): Boolean {
        return try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
            if (am.isLowRamDevice) return true
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            info.totalMem in 1L..4_600_000_000L
        } catch (_: Throwable) {
            false
        }
    }

    private fun writeHevConfigFile(socksPort: Int, config: VpnConfig, logPath: String): File {
        val lowRam = isConstrainedRamDevice()
        val tcpBuf = if (lowRam) 65536 else 131072
        val udpRecvBuf = if (lowRam) 524288 else 1048576
        val udpCopyNums = if (lowRam) 64 else 128
        val maxSessions = if (lowRam) 512 else 1024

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
        sb.append("  tcp-buffer-size: ").append(tcpBuf).append('\n')
        sb.append("  udp-recv-buffer-size: ").append(udpRecvBuf).append('\n')
        sb.append("  udp-copy-buffer-nums: ").append(udpCopyNums).append('\n')
        sb.append("  max-session-count: ").append(maxSessions).append('\n')
        sb.append("  connect-timeout: 10000\n")
        sb.append("  tcp-read-write-timeout: 180000\n")
        sb.append("  udp-read-write-timeout: 45000\n")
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
                val txRate = (tx - lastTx).coerceAtLeast(0L)
                val rxRate = (rx - lastRx).coerceAtLeast(0L)
                lastTx = tx
                lastRx = rx

                val shouldBroadcast = uiVisible || (tick % 10 == 0)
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

                if ((uiVisible || (tick % 2 == 0)) && VpnStateBus.state.value == VpnState.CONNECTED) {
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
                delay(1_000)
            }
        }
    }

    private fun stopWithError(errorState: VpnState, errorMessage: String) {
        shouldRun = false
        sessionSeq.incrementAndGet()
        runningConfigFingerprint = ""
        ConfigStore.setLastConnected(this, false)
        VpnWatchdogReceiver.cancelWatchdog(this)
        cancelQuickReviveCheck()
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
        sessionSeq.incrementAndGet()
        runningConfigFingerprint = ""
        if (userInitiated) {
            ConfigStore.setLastConnected(this, false)
            VpnWatchdogReceiver.cancelWatchdog(this)
            cancelQuickReviveCheck()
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
        sessionNetwork = null
        lastSetUnderlyingNetwork = null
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
        for (net in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(net) ?: continue
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            ) {
                trackedNetworks[net] = buildTransportInfo(caps)
            }
        }
        underlyingNetwork = pickBestNetwork(currentMobileDataOnly)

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
        trackedNetworks.clear()
        networkCallbackRegistered = false
    }

    private fun buildTransportInfo(caps: NetworkCapabilities?): TransportInfo {
        if (caps == null) {
            return TransportInfo(
                isEthernet = false,
                isWifi = false,
                isCellular = false,
                hasInternet = true
            )
        }
        return TransportInfo(
            isEthernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
            isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
            isCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
            hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        )
    }

    private fun pickBestNetwork(mobileOnly: Boolean): Network? {
        val candidates = trackedNetworks.entries.filter { it.value.hasInternet }
        if (candidates.isEmpty()) return null
        if (mobileOnly) {
            return candidates.firstOrNull { it.value.isCellular }?.key
        }
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val active = cm?.activeNetwork
        if (active != null && trackedNetworks[active]?.hasInternet == true) {
            return active
        }
        return candidates.maxByOrNull { it.value.priority }?.key
    }

    private fun updateUnderlyingNetwork(best: Network?) {
        underlyingNetwork = best
        if (tunInterface != null && best != null && best != lastSetUnderlyingNetwork) {
            try {
                setUnderlyingNetworks(arrayOf(best))
                lastSetUnderlyingNetwork = best
            } catch (_: Exception) {
            }
        }
    }

    private fun refreshTrackedNetworksSnapshot(config: VpnConfig) {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        for (net in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(net) ?: continue
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            ) {
                trackedNetworks[net] = buildTransportInfo(caps)
            }
        }
        underlyingNetwork = pickBestNetwork(config.mobileDataOnly)
    }

    private fun hasUsablePhysicalNetwork(config: VpnConfig): Boolean {
        if (pickBestNetwork(config.mobileDataOnly) != null) return true
        refreshTrackedNetworksSnapshot(config)
        return pickBestNetwork(config.mobileDataOnly) != null
    }

    private fun isWifiConnectedNow(): Boolean {
        if (trackedNetworks.values.any { it.isWifi }) return true
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        return cm.allNetworks.any { net ->
            val caps = cm.getNetworkCapabilities(net) ?: return@any false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }
    }

    private suspend fun waitForNetworkAvailable(config: VpnConfig) {
        while (serviceScope.isActive && shouldRun) {
            while (networkSignalChannel.tryReceive().isSuccess) {
                // Limpiar señales previas antes de re-evaluar
            }
            if (hasUsablePhysicalNetwork(config)) break
            withTimeoutOrNull(4_000L) {
                networkSignalChannel.receive()
            }
        }
    }

    private suspend fun waitOrNetworkSignal(delayMs: Long) {
        while (networkSignalChannel.tryReceive().isSuccess) {
            // Limpiar señales previas
        }
        withTimeoutOrNull(delayMs) {
            networkSignalChannel.receive()
        }
    }

    private fun scheduleQuickReviveCheck() {
        val am = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(this, VpnWatchdogReceiver::class.java).apply {
            action = ACTION_QUICK_WATCHDOG
        }
        val pi = PendingIntent.getBroadcast(
            this,
            QUICK_WATCHDOG_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        try {
            am.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + 3_000L,
                pi
            )
        } catch (_: Throwable) {
        }
    }

    private fun cancelQuickReviveCheck() {
        val am = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(this, VpnWatchdogReceiver::class.java).apply {
            action = ACTION_QUICK_WATCHDOG
        }
        val pi = PendingIntent.getBroadcast(
            this,
            QUICK_WATCHDOG_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        try {
            am.cancel(pi)
        } catch (_: Throwable) {
        }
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
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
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
        private const val ACTION_QUICK_WATCHDOG = "com.hcyoni.vpn.ACTION_VPN_WATCHDOG_QUICK"
        private const val QUICK_WATCHDOG_REQUEST_CODE = 7310
        private const val CHANNEL_ID = "hc_yoni_vpn_channel"
        private const val NOTIFICATION_ID = 1001
    }
}
