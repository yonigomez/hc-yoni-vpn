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
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket

class SshAuthException(
    message: String,
    val isAccountExpired: Boolean
) : IOException(message)

class SshTunnelManager {

    @Volatile
    var session: Session? = null
        private set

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
        socketProtector: (Socket) -> Unit
    ): Session {
        disconnect()
        lastServerHint = ""
        VpnStateBus.setServerBanner(null)

        val hideServer = config.lockServerAndProxy || config.usePanelMode
        val hideCreds = config.lockCredentials || config.forceHwidAuth

        val hiddenTerms = if (hideServer) {
            (config.sshHost.split(";") + config.proxyHost.split(";") + config.sniHost.split(";"))
                .map { it.trim() }
                .filter { it.length >= 3 }
        } else {
            emptyList()
        }

        JSch.setLogger(object : Logger {
            override fun isEnabled(level: Int): Boolean = level >= Logger.WARN
            override fun log(level: Int, message: String?) {
                if (message.isNullOrBlank()) return
                val lower = message.lowercase()
                if (lower.contains("expir") || lower.contains("vencid") || lower.contains("disconnect")) {
                    lastServerHint = message
                }
                if (hideServer) {
                    if (message.contains("Permanently added", ignoreCase = true) ||
                        hiddenTerms.any { message.contains(it, ignoreCase = true) }
                    ) {
                        VpnStateBus.log("SSH", "Error de conexión con el servidor protegido", LogLevel.WARN)
                        return
                    }
                }
                val mapped = if (level >= Logger.ERROR) LogLevel.ERROR else LogLevel.WARN
                VpnStateBus.log("SSH", if (hideServer) "Aviso de sesión SSH" else message, mapped)
            }
        })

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

        val jsch = JSch()
        if (!usingHwidAuto && config.privateKey.isNotBlank()) {
            val passphrase = config.password.takeIf { it.isNotEmpty() }?.toByteArray(Charsets.UTF_8)
            jsch.addIdentity(
                "hcyoni_key",
                config.privateKey.trim().toByteArray(Charsets.UTF_8),
                null,
                passphrase
            )
        }

        val newSession = jsch.getSession(effectiveUsername, config.sshHost.trim(), config.sshPort)
        if (effectivePassword.isNotEmpty() && (usingHwidAuto || config.privateKey.isBlank())) {
            newSession.setPassword(effectivePassword)
        }

        newSession.setConfig("StrictHostKeyChecking", "no")
        newSession.setConfig("Compression", "no")
        // 128 KB (4x más ágil que 32 KB por defecto, exactamente alineado a la ventana del canal SSH)
        newSession.setConfig("max_input_buffer_size", "131072")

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
            override fun getPassphrase(): String = effectivePassword
            override fun getPassword(): String = effectivePassword
            override fun promptPassword(message: String?): Boolean = true
            override fun promptPassphrase(message: String?): Boolean = true
            override fun promptYesNo(message: String?): Boolean = true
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
                return Array(count) { effectivePassword }
            }
        }

        newSession.setSocketFactory(object : SocketFactory {
            override fun createSocket(host: String, port: Int): Socket {
                return PayloadInjector.connectAndInject(
                    config = config,
                    socketProtector = socketProtector,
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

        val effectiveAliveSec = config.keepAliveIntervalSec.coerceIn(5, 120)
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
            val msg = je.message.orEmpty()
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
            if (hideServer) {
                throw IOException("Error de conexión con el servidor")
            }
            throw je
        }

        VpnStateBus.log(
            "SSH",
            if (hideServer) "Túnel SSH establecido (servidor protegido)" else "Túnel SSH establecido (${newSession.serverVersion})",
            LogLevel.SUCCESS
        )
        session = newSession
        return newSession
    }

    fun isConnected(): Boolean = session?.isConnected == true

    fun disconnect() {
        val current = session
        session = null
        try {
            current?.disconnect()
        } catch (_: Exception) {
        }
    }
}
