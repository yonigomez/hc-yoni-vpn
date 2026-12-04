package com.hcyoni.vpn.util

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.hcyoni.vpn.model.VpnConfig
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object SecurityAndDeviceHelper {

    private const val APP_MASTER_SECRET = "HC_YONI_JONATHAN_GASTON_GOMEZ_3873063499_AES256_V2"
    private const val PREFIX_NO_PASS = "HCYONI2:N:"
    private const val PREFIX_WITH_PASS = "HCYONI2:P:"

    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val LOCAL_KEY_ALIAS = "hc_yoni_local_config_aes_v1"
    private const val PREFIX_LOCAL_KS = "HCYONI_LOCAL_KS1:"
    private const val PREFIX_LOCAL_DEV = "HCYONI_LOCAL_DEV1:"
    private val keystoreLock = Any()

    @SuppressLint("HardwareIds")
    fun getDeviceHwid(context: Context): String {
        val androidId = try {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown"
        } catch (_: Exception) {
            "unknown"
        }
        val seed = "$androidId|${Build.MANUFACTURER}|${Build.MODEL}|${Build.BOARD}|hc_yoni"
        val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02X".format(it) }.take(12)
        return "HCY-${hex.substring(0, 4)}-${hex.substring(4, 8)}-${hex.substring(8, 12)}"
    }

    fun isDeviceRooted(): Boolean {
        val buildTags = Build.TAGS
        if (buildTags != null && buildTags.contains("test-keys")) return true

        val paths = arrayOf(
            "/system/app/Superuser.apk",
            "/sbin/su",
            "/system/bin/su",
            "/system/xbin/su",
            "/data/local/xbin/su",
            "/data/local/bin/su",
            "/system/sd/xbin/su",
            "/system/bin/failsafe/su",
            "/data/local/su",
            "/su/bin/su",
            "/system/xbin/daemonsu"
        )
        return paths.any {
            try {
                File(it).exists()
            } catch (_: Exception) {
                false
            }
        }
    }

    fun isUsingMobileData(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val active = cm.activeNetwork
        val activeCaps = if (active != null) cm.getNetworkCapabilities(active) else null
        if (activeCaps != null && activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
            return activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }
        var hasCell = false
        var hasWifi = false
        for (net in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(net) ?: continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) hasCell = true
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) hasWifi = true
        }
        return hasCell && !hasWifi
    }

    fun encryptLocalStorage(context: Context, plainText: String): String {
        val plainBytes = plainText.toByteArray(Charsets.UTF_8)
        return try {
            val key = getOrCreateKeystoreAesKey()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val encrypted = cipher.doFinal(plainBytes)
            val combined = ByteArray(1 + iv.size + encrypted.size)
            combined[0] = iv.size.toByte()
            System.arraycopy(iv, 0, combined, 1, iv.size)
            System.arraycopy(encrypted, 0, combined, 1 + iv.size, encrypted.size)
            PREFIX_LOCAL_KS + Base64.encodeToString(combined, Base64.NO_WRAP)
        } catch (_: Throwable) {
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val key = deriveDeviceLocalAesKey(context)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            val encrypted = cipher.doFinal(plainBytes)
            val combined = ByteArray(iv.size + encrypted.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(encrypted, 0, combined, iv.size, encrypted.size)
            PREFIX_LOCAL_DEV + Base64.encodeToString(combined, Base64.NO_WRAP)
        }
    }

    fun decryptLocalStorage(context: Context, storedText: String): String {
        val trimmed = storedText.trim()
        return when {
            trimmed.startsWith(PREFIX_LOCAL_KS) -> {
                val combined = Base64.decode(trimmed.removePrefix(PREFIX_LOCAL_KS), Base64.NO_WRAP)
                if (combined.size <= 13) throw IllegalArgumentException("Datos locales inválidos")
                val ivLen = combined[0].toInt() and 0xFF
                if (ivLen <= 0 || combined.size <= 1 + ivLen) {
                    throw IllegalArgumentException("IV local inválido")
                }
                val iv = combined.copyOfRange(1, 1 + ivLen)
                val ciphertext = combined.copyOfRange(1 + ivLen, combined.size)
                val key = getOrCreateKeystoreAesKey()
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                String(cipher.doFinal(ciphertext), Charsets.UTF_8)
            }
            trimmed.startsWith(PREFIX_LOCAL_DEV) -> {
                val combined = Base64.decode(trimmed.removePrefix(PREFIX_LOCAL_DEV), Base64.NO_WRAP)
                if (combined.size <= 12) throw IllegalArgumentException("Datos locales inválidos")
                val iv = combined.copyOfRange(0, 12)
                val ciphertext = combined.copyOfRange(12, combined.size)
                val key = deriveDeviceLocalAesKey(context)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                String(cipher.doFinal(ciphertext), Charsets.UTF_8)
            }
            trimmed.startsWith("{") -> trimmed
            else -> throw IllegalArgumentException("Formato de configuración local inválido")
        }
    }

    private fun getOrCreateKeystoreAesKey(): SecretKey {
        synchronized(keystoreLock) {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val existing = ks.getKey(LOCAL_KEY_ALIAS, null) as? SecretKey
            if (existing != null) return existing

            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            val spec = KeyGenParameterSpec.Builder(
                LOCAL_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            gen.init(spec)
            return gen.generateKey()
        }
    }

    @SuppressLint("HardwareIds")
    private fun deriveDeviceLocalAesKey(context: Context): SecretKeySpec {
        val androidId = try {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: "local"
        } catch (_: Exception) {
            "local"
        }
        val material = "$APP_MASTER_SECRET|$androidId|${context.packageName}|local_store"
        val hash = MessageDigest.getInstance("SHA-256").digest(material.toByteArray(Charsets.UTF_8))
        return SecretKeySpec(hash, "AES")
    }

    fun encryptYoniConfig(config: VpnConfig, filePassword: String = ""): String {
        val json = config.toJson(includeSecrets = true).toByteArray(Charsets.UTF_8)
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val key = deriveAesKey(filePassword)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val encrypted = cipher.doFinal(json)

        val combined = ByteArray(iv.size + encrypted.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(encrypted, 0, combined, iv.size, encrypted.size)

        val b64 = Base64.encodeToString(combined, Base64.NO_WRAP)
        return if (filePassword.isNotEmpty()) {
            "$PREFIX_WITH_PASS$b64"
        } else {
            "$PREFIX_NO_PASS$b64"
        }
    }

    fun requiresPassword(rawContent: String): Boolean {
        return rawContent.trim().startsWith(PREFIX_WITH_PASS)
    }

    fun decryptYoniConfig(rawContent: String, filePassword: String = ""): VpnConfig {
        val trimmed = rawContent.trim()
        return when {
            trimmed.startsWith(PREFIX_NO_PASS) -> {
                val payload = trimmed.removePrefix(PREFIX_NO_PASS)
                val json = decryptBytes(payload, "")
                VpnConfig.fromJson(json)
            }
            trimmed.startsWith(PREFIX_WITH_PASS) -> {
                if (filePassword.isEmpty()) {
                    throw IllegalArgumentException("Este archivo requiere contraseña")
                }
                val payload = trimmed.removePrefix(PREFIX_WITH_PASS)
                val json = decryptBytes(payload, filePassword)
                VpnConfig.fromJson(json)
            }
            trimmed.startsWith("{") -> {
                VpnConfig.fromJson(trimmed)
            }
            else -> {
                throw IllegalArgumentException("El archivo no pertenece a hc Yoni o está dañado")
            }
        }
    }

    private fun decryptBytes(base64Data: String, filePassword: String): String {
        val combined = Base64.decode(base64Data, Base64.DEFAULT)
        if (combined.size <= 12) throw IllegalArgumentException("Datos cifrados inválidos")
        val iv = combined.copyOfRange(0, 12)
        val ciphertext = combined.copyOfRange(12, combined.size)

        val key = deriveAesKey(filePassword)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        val plain = cipher.doFinal(ciphertext)
        return String(plain, Charsets.UTF_8)
    }

    private fun deriveAesKey(filePassword: String): SecretKeySpec {
        val material = "$APP_MASTER_SECRET|$filePassword"
        val hash = MessageDigest.getInstance("SHA-256").digest(material.toByteArray(Charsets.UTF_8))
        return SecretKeySpec(hash, "AES")
    }
}
