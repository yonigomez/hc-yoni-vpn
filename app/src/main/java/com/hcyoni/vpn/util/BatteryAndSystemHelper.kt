package com.hcyoni.vpn.util

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.UiModeManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import java.util.Locale

object BatteryAndSystemHelper {

    enum class DeviceVendor {
        SAMSUNG,
        XIAOMI,
        HUAWEI,
        OPPO_REALME,
        VIVO,
        MOTOROLA,
        ZTE,
        ANDROID_TV,
        GENERIC
    }

    enum class PrivateDnsMode {
        OFF,
        AUTOMATIC,
        CUSTOM_HOSTNAME
    }

    data class PrivateDnsInfo(
        val mode: PrivateDnsMode,
        val hostname: String
    ) {
        val isDisabled: Boolean
            get() = mode == PrivateDnsMode.OFF
    }

    data class DeviceProfile(
        val brand: String,
        val model: String,
        val displayName: String,
        val androidVersion: String,
        val vendor: DeviceVendor,
        val isTvDevice: Boolean,
        val isIgnoringBattery: Boolean,
        val isBackgroundRestricted: Boolean,
        val isPowerSaveMode: Boolean,
        val privateDns: PrivateDnsInfo
    ) {
        val isZteOrMotorola: Boolean
            get() = vendor == DeviceVendor.ZTE || vendor == DeviceVendor.MOTOROLA

        val needsAttention: Boolean
            get() = !isIgnoringBattery ||
                isBackgroundRestricted ||
                isPowerSaveMode ||
                privateDns.mode == PrivateDnsMode.CUSTOM_HOSTNAME ||
                (isZteOrMotorola && !privateDns.isDisabled)
    }

    fun isTvDevice(context: Context): Boolean {
        val uiMode = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        if (uiMode?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION) return true
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        if (pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION)
        ) {
            return true
        }
        val hasTouch = pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
        val hasTelephony = pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
        return !hasTouch && !hasTelephony
    }

    fun detectPrivateDns(context: Context): PrivateDnsInfo {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return PrivateDnsInfo(PrivateDnsMode.OFF, "")
        }
        return try {
            val cr = context.contentResolver
            val rawMode = Settings.Global.getString(cr, "private_dns_mode")?.trim()?.lowercase(Locale.US)
            val specifier = Settings.Global.getString(cr, "private_dns_specifier")?.trim().orEmpty()
            when (rawMode) {
                "off" -> PrivateDnsInfo(PrivateDnsMode.OFF, "")
                "hostname" -> PrivateDnsInfo(PrivateDnsMode.CUSTOM_HOSTNAME, specifier)
                "opportunistic", null, "" -> PrivateDnsInfo(PrivateDnsMode.AUTOMATIC, "")
                else -> PrivateDnsInfo(PrivateDnsMode.AUTOMATIC, specifier)
            }
        } catch (_: Exception) {
            PrivateDnsInfo(PrivateDnsMode.OFF, "")
        }
    }

    fun detectDeviceProfile(context: Context): DeviceProfile {
        val rawManuf = Build.MANUFACTURER.trim()
        val rawBrand = Build.BRAND.trim()
        val combinedVendor = "$rawManuf $rawBrand".lowercase(Locale.US)

        val brand = rawManuf.replaceFirstChar {
            if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString()
        }.ifBlank { "Android" }
        val model = Build.MODEL.trim().ifBlank { "Dispositivo" }
        val displayName = if (model.startsWith(brand, ignoreCase = true)) model else "$brand $model"
        val isTv = isTvDevice(context)

        val vendor = when {
            combinedVendor.contains("samsung") -> DeviceVendor.SAMSUNG
            combinedVendor.contains("xiaomi") ||
                combinedVendor.contains("redmi") ||
                combinedVendor.contains("poco") -> DeviceVendor.XIAOMI
            combinedVendor.contains("huawei") || combinedVendor.contains("honor") -> DeviceVendor.HUAWEI
            combinedVendor.contains("oppo") ||
                combinedVendor.contains("realme") ||
                combinedVendor.contains("oneplus") -> DeviceVendor.OPPO_REALME
            combinedVendor.contains("vivo") || combinedVendor.contains("iqoo") -> DeviceVendor.VIVO
            combinedVendor.contains("zte") || combinedVendor.contains("nubia") -> DeviceVendor.ZTE
            combinedVendor.contains("motorola") || combinedVendor.contains("moto") || combinedVendor.contains("lenovo") -> DeviceVendor.MOTOROLA
            isTv -> DeviceVendor.ANDROID_TV
            else -> DeviceVendor.GENERIC
        }

        val androidVer = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"

        return DeviceProfile(
            brand = brand,
            model = model,
            displayName = displayName,
            androidVersion = androidVer,
            vendor = vendor,
            isTvDevice = isTv,
            isIgnoringBattery = isIgnoringBatteryOptimizations(context),
            isBackgroundRestricted = isBackgroundRestricted(context),
            isPowerSaveMode = isPowerSaveMode(context),
            privateDns = detectPrivateDns(context)
        )
    }

    fun getShortBrandLabel(context: Context): String {
        val profile = detectDeviceProfile(context)
        return if (profile.isTvDevice) "TV / ${profile.brand}" else profile.brand
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return try {
            pm.isIgnoringBatteryOptimizations(context.packageName)
        } catch (_: Exception) {
            true
        }
    }

    fun isBackgroundRestricted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        return try {
            am.isBackgroundRestricted
        } catch (_: Exception) {
            false
        }
    }

    fun isPowerSaveMode(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return try {
            pm.isPowerSaveMode
        } catch (_: Exception) {
            false
        }
    }

    @SuppressLint("BatteryLife")
    fun requestIgnoreBatteryOptimization(context: Context) {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (_: Exception) {
            openAppBatterySettings(context)
        }
    }

    fun openAppBatterySettings(context: Context) {
        val appDetails = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(appDetails)
        } catch (_: Exception) {
            val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                context.startActivity(fallback)
            } catch (_: Exception) {
            }
        }
    }

    fun openVpnSystemSettings(context: Context) {
        val intent = Intent(Settings.ACTION_VPN_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (_: Exception) {
            openAppBatterySettings(context)
        }
    }

    fun openPrivateDnsSettings(context: Context) {
        Toast.makeText(
            context,
            "Busca 'DNS privado' (en Red e internet / Más ajustes de conexión) y ponlo en 'Desactivado'",
            Toast.LENGTH_LONG
        ).show()

        val candidates = listOf(
            Intent(Settings.ACTION_WIRELESS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (intent in candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return
            } catch (_: Throwable) {
            }
        }
    }

    fun getVendorActionButtonLabel(vendor: DeviceVendor): String? {
        return when (vendor) {
            DeviceVendor.SAMSUNG -> "2. Abrir Nunca Suspendidas (Samsung)"
            DeviceVendor.XIAOMI -> "2. Activar Inicio Automático (Xiaomi)"
            DeviceVendor.HUAWEI -> "2. Gestión de Inicio (Huawei)"
            DeviceVendor.OPPO_REALME -> "2. Permitir en 2º plano (Oppo/Realme)"
            DeviceVendor.VIVO -> "2. Permitir en 2º plano (Vivo)"
            DeviceVendor.MOTOROLA, DeviceVendor.ZTE, DeviceVendor.ANDROID_TV, DeviceVendor.GENERIC -> null
        }
    }

    fun openVendorBackgroundSettings(context: Context) {
        val profile = detectDeviceProfile(context)
        val candidates: List<Intent> = when (profile.vendor) {
            DeviceVendor.SAMSUNG -> listOf(
                Intent().setComponent(
                    ComponentName(
                        "com.samsung.android.lool",
                        "com.samsung.android.sm.battery.ui.BatteryActivity"
                    )
                ),
                Intent().setComponent(
                    ComponentName(
                        "com.samsung.android.lool",
                        "com.samsung.android.sm.ui.battery.BatteryActivity"
                    )
                ),
                Intent().setComponent(
                    ComponentName(
                        "com.samsung.android.sm",
                        "com.samsung.android.sm.ui.battery.BatteryActivity"
                    )
                )
            )
            DeviceVendor.XIAOMI -> listOf(
                Intent("miui.intent.action.OP_AUTO_START").addCategory(Intent.CATEGORY_DEFAULT),
                Intent().setComponent(
                    ComponentName(
                        "com.miui.securitycenter",
                        "com.miui.permcenter.autostart.AutoStartManagementActivity"
                    )
                )
            )
            DeviceVendor.HUAWEI -> listOf(
                Intent().setComponent(
                    ComponentName(
                        "com.huawei.systemmanager",
                        "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
                    )
                ),
                Intent().setComponent(
                    ComponentName(
                        "com.huawei.systemmanager",
                        "com.huawei.systemmanager.optimize.process.ProtectActivity"
                    )
                )
            )
            DeviceVendor.OPPO_REALME -> listOf(
                Intent().setComponent(
                    ComponentName(
                        "com.coloros.safecenter",
                        "com.coloros.safecenter.permission.startup.StartupAppListActivity"
                    )
                ),
                Intent().setComponent(
                    ComponentName(
                        "com.oplus.safecenter",
                        "com.oplus.safecenter.permission.startup.StartupAppListActivity"
                    )
                )
            )
            DeviceVendor.VIVO -> listOf(
                Intent().setComponent(
                    ComponentName(
                        "com.iqoo.secure",
                        "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"
                    )
                ),
                Intent().setComponent(
                    ComponentName(
                        "com.vivo.permissionmanager",
                        "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"
                    )
                )
            )
            else -> emptyList()
        }

        for (candidate in candidates) {
            try {
                candidate.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(candidate)
                val tip = when (profile.vendor) {
                    DeviceVendor.SAMSUNG -> "Entra a 'Límites de uso en segundo plano' → 'Aplicaciones nunca suspendidas' → agrega HC YONI"
                    DeviceVendor.XIAOMI -> "Activa 'Inicio automático' para HC YONI"
                    else -> "Permite la ejecución en segundo plano para HC YONI"
                }
                Toast.makeText(context, tip, Toast.LENGTH_LONG).show()
                return
            } catch (_: Throwable) {
            }
        }

        Toast.makeText(context, "Toca 'Batería' → elige 'Sin restricciones'", Toast.LENGTH_LONG).show()
        openAppBatterySettings(context)
    }

    fun isSamsungDevice(): Boolean {
        return Build.MANUFACTURER.equals("samsung", ignoreCase = true)
    }

    fun getBackgroundProtectionGuide(profile: DeviceProfile? = null): String {
        val vendor = profile?.vendor ?: when {
            isSamsungDevice() -> DeviceVendor.SAMSUNG
            Build.MANUFACTURER.equals("xiaomi", ignoreCase = true) ||
                Build.MANUFACTURER.equals("redmi", ignoreCase = true) ||
                Build.MANUFACTURER.equals("poco", ignoreCase = true) -> DeviceVendor.XIAOMI
            else -> DeviceVendor.GENERIC
        }

        val tvExtra = if (profile?.isTvDevice == true && vendor != DeviceVendor.ANDROID_TV) {
            "\n\nTV detectado: activa el Modo TV en Ajustes si usas control remoto."
        } else {
            ""
        }

        val base = when (vendor) {
            DeviceVendor.SAMSUNG ->
                "HC YONI funciona sin suspenderse en todos los teléfonos. Si en tu Samsung notas cortes al apagar la pantalla:\n\n" +
                    "1. Toca '1. Permitir sin restricciones de batería'.\n" +
                    "2. Toca '2. Abrir Nunca Suspendidas' (Ajustes → Cuidado del dispositivo → Batería → Límites de uso en segundo plano → Aplicaciones nunca suspendidas) y agrega HC YONI.\n" +
                    "3. Si la VPN no navega, revisa abajo que el DNS Privado esté Desactivado."
            DeviceVendor.XIAOMI ->
                "En Xiaomi / Redmi / Poco (MIUI / HyperOS):\n\n" +
                    "1. Toca '1. Permitir sin restricciones de batería'.\n" +
                    "2. Activa 'Inicio automático' para HC YONI.\n" +
                    "3. En recientes, ponle candado a HC YONI.\n" +
                    "4. Si no navega, revisa que el DNS Privado del teléfono esté Desactivado."
            DeviceVendor.ZTE, DeviceVendor.MOTOROLA ->
                "En celulares ${profile?.brand ?: "ZTE / Motorola"}:\n\n" +
                    "1. IMPORTANTE: Muchos ZTE y Motorola bloquean la conexión VPN cuando 'DNS privado' está en Automático o activado. Toca abajo 'Desactivar DNS Privado del Celular' y déjalo en Desactivado.\n" +
                    "2. Toca '1. Permitir sin restricciones de batería'.\n" +
                    "3. En Ajustes de la App → Batería, selecciona 'Sin restricciones'."
            DeviceVendor.HUAWEI ->
                "En Huawei / Honor:\n\n" +
                    "1. Toca '1. Permitir sin restricciones de batería'.\n" +
                    "2. En 'Gestión de inicio', desactiva 'Administrar automáticamente' para HC YONI.\n" +
                    "3. Deja el DNS Privado del celular en Desactivado."
            DeviceVendor.OPPO_REALME, DeviceVendor.VIVO ->
                "En Oppo / Realme / OnePlus / Vivo:\n\n" +
                    "1. Toca '1. Permitir sin restricciones de batería'.\n" +
                    "2. Permite el inicio automático y actividad en segundo plano sin restricciones.\n" +
                    "3. Deja el DNS Privado del celular en Desactivado."
            DeviceVendor.ANDROID_TV ->
                "En Smart TV / TV Box:\n\n" +
                    "1. Toca '1. Permitir sin restricciones de batería' para evitar cortes cuando la TV entra en reposo.\n" +
                    "2. Activa el Modo TV en Ajustes para manejar todo con el control remoto."
            DeviceVendor.GENERIC ->
                "Si notas cortes al apagar la pantalla o la VPN conecta pero no navega:\n\n" +
                    "1. Toca '1. Permitir sin restricciones de batería'.\n" +
                    "2. Si no conecta o no navega, toca 'Desactivar DNS Privado del Celular' y cámbialo a Desactivado.\n" +
                    "3. Opcional: activa 'VPN siempre activa' en Ajustes VPN."
        }
        return base + tvExtra
    }
}
