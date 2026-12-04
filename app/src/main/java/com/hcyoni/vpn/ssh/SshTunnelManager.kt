package com.hcyoni.vpn.ssh

import android.os.Build
import android.os.Process
import com.hcyoni.vpn.data.VpnStateBus
import com.hcyoni.vpn.model.LogLevel
import com.hcyoni.vpn.model.VpnConfig
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Logger
import com.jcraft.jsch.Session
import com.jcraft.jsch.SocketFactory
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket

class SshAuthException(
    message: String,
    val isAccountExpired: Boolean
) : IOException(message)

class SshHostKeyException(
    message: String
) : IOException(message)

class SshTunnelManager {

    @Volatile
    var session: Session? = null
        private set

    @Volatile
    private var activeConnectingSocket: Socket? = null

    @Volatile
    private var activeSecretPassword: String? = null

    @Volatile
    var lastServerHint: String = ""
        private set

    fun lastHintIndicatesExpired(): Boolean {
        val h = lastServerHint.lowercase()
        return h.contains("expir") || h.contains("vencid") || h.contains("renovar") ||
            h.contains("caduc") || h.contains("suspend")
    }

    fun connect(
        config: VpnConfig,
        deviceHwid: String,
        knownHostsFile: File? = null,
        socketProtector: (Socket) -> Unit
    ): Session {
        disconnect()
        lastServerHint = ""
        VpnStateBus.setServerBanner(null)

        val hideServer = config.lockServerAndProxy || config.usePanelMode
        val hideCreds = config.lockCredentials || config.forceHwidAuth

        activeLoggerMask = hideServer to config.sshHost
        installGlobalLoggerOnce()

        val usingHwidAuto = config.forceHwidAuth || (
            config.useHwidWhenEmpty &&
                config.username.isBlank() &&
                config.password.isBlank() &&
                config.privateKey.isBlank()
            )

        val effectiveUsername = if (usingHwidAuto) deviceHwid else config.username.trim()
        val effectivePassword = if (usingHwidAuto) deviceHwid else config.password

        if (effectiveUsername.isBlank()) {
            throw SshAuthException("Falta ingresar el Usuario SSH", false)
        }

        if (usingHwidAuto) {
            VpnStateBus.log("SSH", "Autenticando con HWID ($deviceHwid)", LogLevel.INFO)
        }

        activeSecretPassword = effectivePassword

        val jsch = JSch()
        var strictHostMode = "no"
        if (knownHostsFile != null) {
            try {
                if (!knownHostsFile.exists()) {
                    knownHostsFile.parentFile?.mkdirs()
                    knownHostsFile.createNewFile()
                }
                jsch.setKnownHosts(knownHostsFile.absolutePath)
                strictHostMode = "ask"
            } catch (_: Throwable) {
                strictHostMode = "no"
            }
        }

        if (!usingHwidAuto && config.privateKey.isNotBlank()) {
            val passphrase = effectivePassword.takeIf { it.isNotEmpty() }?.toByteArray(Charsets.UTF_8)
            jsch.addIdentity(
                "hcyoni_key",
                config.privateKey.trim().toByteArray(Charsets.UTF_8),
                null,
                passphrase
            )
            passphrase?.fill(0)
        }

        val newSession = jsch.getSession(effectiveUsername, config.sshHost.trim(), config.sshPort)
        if (effectivePassword.isNotEmpty() && (usingHwidAuto || config.privateKey.isBlank())) {
            newSession.setPassword(effectivePassword)
        }

        newSession.setConfig("StrictHostKeyChecking", strictHostMode)
        newSession.setConfig("Compression", "no")
        newSession.setConfig("max_input_buffer_size", "262144")

        val is64Bit = Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()
        val preferredCiphers = if (is64Bit) {
            "aes128-gcm@openssh.com,aes128-ctr,aes256-gcm@openssh.com,aes256-ctr"
        } else {
            "aes128-ctr,aes128-gcm@openssh.com,aes256-ctr,aes256-gcm@openssh.com"
        }
        newSession.setConfig("cipher.c2s", preferredCiphers)
        newSession.setConfig("cipher.s2c", preferredCiphers)
        newSession.setConfig(
            "PreferredAuthentications",
            if (!usingHwidAuto && config.privateKey.isNotBlank()) {
                "publickey,password,keyboard-interactive"
            } else {
                "password,keyboard-interactive,publickey"
            }
        )

        newSession.userInfo = object : UserInfo, UIKeyboardInteractive {
            override fun getPassphrase(): String = activeSecretPassword.orEmpty()
            override fun getPassword(): String = activeSecretPassword.orEmpty()
            override fun promptPassword(message: String?): Boolean = true
            override fun promptPassphrase(message: String?): Boolean = true
            override fun promptYesNo(message: String?): Boolean {
                val txt = message.orEmpty()
                if (txt.contains("authenticity", ignoreCase = true) ||
                    txt.contains("fingerprint", ignoreCase = true)
                ) {
                    val fpLine = txt.lineSequence()
                        .firstOrNull {
                            it.contains("fingerprint", ignoreCase = true) ||
                                it.contains("SHA256:", ignoreCase = true)
                        }
                        ?.trim()
                        .orEmpty()
                    val safeLog = if (hideServer || fpLine.isEmpty()) {
                        "Huella SSH del servidor registrada (TOFU)"
                    } else {
                        "Huella SSH registrada (TOFU): $fpLine"
                    }
                    VpnStateBus.log("Seguridad", safeLog, LogLevel.INFO)
                }
                return true
            }

            override fun showMessage(message: String?) {
                val clean = message?.trim().orEmpty()
                if (clean.isEmpty()) return
                lastServerHint = clean
                if (!config.hideServerBanner) {
                    VpnStateBus.log("Mensaje VPS", "Mensaje del servidor:", LogLevel.INFO)
                    VpnStateBus.logHtmlBanner("Banner VPS", clean)
                }
            }

            override fun promptKeyboardInteractive(
                destination: String?,
                name: String?,
                instruction: String?,
                prompt: Array<out String>?,
                echo: BooleanArray?
            ): Array<String> {
                val info = listOfNotNull(name, instruction, prompt?.joinToString(" "))
                    .joinToString(" ")
                    .trim()
                if (info.isNotEmpty()) lastServerHint = info
                val count = prompt?.size ?: 0
                val pass = activeSecretPassword.orEmpty()
                return Array(count) { pass }
            }
        }

        newSession.setSocketFactory(object : SocketFactory {
            override fun createSocket(host: String, port: Int): Socket {
                return PayloadInjector.connectAndInject(
                    config = config,
                    socketProtector = socketProtector,
                    onSocketCreated = { sock -> activeConnectingSocket = sock },
                    onLog = { msg, level -> VpnStateBus.log("Payload", msg, level) }
                )
            }

            override fun getInputStream(socket: Socket): InputStream {
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
                } catch (_: Throwable) {
                }
                return socket.getInputStream()
            }

            override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()
        })

        val effectiveAliveSec = config.keepAliveIntervalSec.coerceIn(10, 60)
        newSession.serverAliveInterval = effectiveAliveSec * 1000
        newSession.serverAliveCountMax = 3

        val authMsg = when {
            usingHwidAuto && hideServer -> "Autenticando sesión HWID en servidor protegido..."
            hideServer && hideCreds -> "Autenticando sesión protegida..."
            hideServer -> "Autenticando usuario '$effectiveUsername' en servidor protegido..."
            hideCreds -> "Autenticando credenciales protegidas en ${config.sshHost}:${config.sshPort}..."
            else -> "Autenticando usuario '$effectiveUsername' en ${config.sshHost}:${config.sshPort}..."
        }
        VpnStateBus.log("SSH", authMsg, LogLevel.INFO)

        try {
            newSession.connect(15_000)
        } catch (je: JSchException) {
            activeConnectingSocket = null
            activeSecretPassword = null
            val cause = je.cause
            if (cause is ProxyRejectedException) {
                throw cause
            }
            val msg = je.message.orEmpty()
            if (msg.contains("HostKey has been changed", ignoreCase = true) ||
                msg.contains("reject HostKey", ignoreCase = true)
            ) {
                val hostErr = "La clave SSH del servidor cambió o no coincide (protección anti-MITM). Si reinstalaste tu VPS, borra la configuración actual y vuelve a conectar."
                VpnStateBus.log("Seguridad", "❌ $hostErr", LogLevel.ERROR)
                throw SshHostKeyException(hostErr)
            }

            val isAuthError = msg.contains("Auth fail", ignoreCase = true) ||
                msg.contains("Auth cancel", ignoreCase = true) ||
                msg.contains("USERAUTH fail", ignoreCase = true)

            if (lastHintIndicatesExpired()) {
                val expiredTxt = "Tu cuenta está vencida en el servidor. ¡Es hora de renovar!"
                VpnStateBus.log("Cuenta", "❌ $expiredTxt", LogLevel.ERROR)
                throw SshAuthException(expiredTxt, isAccountExpired = true)
            }
            if (isAuthError) {
                val badCredsTxt = if (usingHwidAuto) {
                    "Tu HWID no está autorizado o tu cuenta está vencida. ¡Es hora de renovar o registrar tu HWID!"
                } else {
                    "Usuario o contraseña incorrectos (o cuenta vencida en la VPS). Revisa tus datos o renueva tu acceso."
                }
                VpnStateBus.log("Acceso", "❌ $badCredsTxt", LogLevel.ERROR)
                throw SshAuthException(badCredsTxt, isAccountExpired = false)
            }
            throw je
        } catch (t: Throwable) {
            activeConnectingSocket = null
            activeSecretPassword = null
            throw t
        } finally {
            activeConnectingSocket = null
        }

        VpnStateBus.log(
            "SSH",
            if (hideServer) "Túnel SSH establecido y verificado" else "Túnel SSH establecido (${newSession.serverVersion})",
            LogLevel.SUCCESS
        )
        session = newSession
        return newSession
    }

    fun sendKeepAliveProbe(): Boolean {
        val current = session ?: return false
        if (!current.isConnected) return false
        return try {
            current.sendKeepAliveMsg()
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun isConnected(): Boolean = session?.isConnected == true

    fun disconnect() {
        val connecting = activeConnectingSocket
        activeConnectingSocket = null
        try {
            connecting?.close()
        } catch (_: Throwable) {
        }

        val current = session
        session = null
        activeSecretPassword = null
        lastServerHint = ""
        activeLoggerMask = null
        try {
            current?.disconnect()
        } catch (_: Throwable) {
        }
    }

    companion object {
        @Volatile
        private var loggerInstalled = false

        @Volatile
        private var activeLoggerMask: Pair<Boolean, String>? = null

        private fun installGlobalLoggerOnce() {
            if (loggerInstalled) return
            loggerInstalled = true
            JSch.setLogger(object : Logger {
                override fun isEnabled(level: Int): Boolean = level >= Logger.WARN
                override fun log(level: Int, message: String?) {
                    if (message.isNullOrBlank()) return
                    val mask = activeLoggerMask
                    val hideServer = mask?.first ?: false
                    val sshHost = mask?.second.orEmpty()
                    if (hideServer && (message.contains("Permanently added", ignoreCase = true) ||
                            (sshHost.isNotBlank() && message.contains(sshHost, ignoreCase = true)))
                    ) {
                        VpnStateBus.log("SSH", "Llave del servidor verificada", LogLevel.INFO)
                        return
                    }
                    val mapped = if (level >= Logger.ERROR) LogLevel.ERROR else LogLevel.WARN
                    VpnStateBus.log("SSH", message, mapped)
                }
            })
        }
    }
}
