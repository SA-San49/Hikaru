package mihon.feature.airingschedule.notification

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * Opens the OEM-specific Autostart / Background Launch settings screen (Vivo iManager,
 * Xiaomi HyperOS/MIUI, Oppo ColorOS, Realme UI, OnePlus OxygenOS, Huawei/Honor, Asus, Samsung,
 * Transsion) with a safe fallback to Battery / App Info settings.
 *
 * Many OEM ROMs silently block `BOOT_COMPLETED` / `LOCKED_BOOT_COMPLETED` after a restart until
 * the user explicitly enables Autostart for the app.
 */
object ScheduleAutoStartHelper {

    private fun manufacturerKey(): String =
        "${Build.MANUFACTURER} ${Build.BRAND}".lowercase()

    fun oemDisplayName(): String? {
        val m = manufacturerKey()
        return when {
            "vivo" in m || "iqoo" in m -> "Vivo"
            "xiaomi" in m || "redmi" in m || "poco" in m -> "Xiaomi"
            "oppo" in m -> "Oppo"
            "realme" in m -> "Realme"
            "oneplus" in m -> "OnePlus"
            "honor" in m -> "Honor"
            "huawei" in m -> "Huawei"
            "asus" in m -> "Asus"
            "samsung" in m -> "Samsung"
            "infinix" in m || "tecno" in m || "itel" in m -> "Transsion"
            else -> null
        }
    }

    private fun candidateComponents(): List<ComponentName> {
        val m = manufacturerKey()
        return when {
            "vivo" in m || "iqoo" in m -> listOf(
                ComponentName(
                    "com.vivo.permissionmanager",
                    "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
                ),
                ComponentName(
                    "com.iqoo.secure",
                    "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager",
                ),
                ComponentName(
                    "com.iqoo.secure",
                    "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity",
                ),
                ComponentName(
                    "com.vivo.permissionmanager",
                    "com.vivo.permissionmanager.activity.PurviewTabActivity",
                ),
                ComponentName(
                    "com.vivo.abe",
                    "com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity",
                ),
            )
            "xiaomi" in m || "redmi" in m || "poco" in m -> listOf(
                ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity",
                ),
            )
            "oppo" in m || "realme" in m -> listOf(
                ComponentName(
                    "com.coloros.safecenter",
                    "com.coloros.safecenter.permission.startup.StartupAppListActivity",
                ),
                ComponentName(
                    "com.coloros.safecenter",
                    "com.coloros.safecenter.startupapp.StartupAppListActivity",
                ),
                ComponentName(
                    "com.oppo.safe",
                    "com.oppo.safe.permission.startup.StartupAppListActivity",
                ),
            )
            "oneplus" in m -> listOf(
                ComponentName(
                    "com.oneplus.security",
                    "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity",
                ),
                ComponentName(
                    "com.coloros.safecenter",
                    "com.coloros.safecenter.permission.startup.StartupAppListActivity",
                ),
            )
            "huawei" in m || "honor" in m -> listOf(
                ComponentName(
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
                ),
                ComponentName(
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.optimize.process.ProtectActivity",
                ),
                ComponentName(
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity",
                ),
            )
            "asus" in m -> listOf(
                ComponentName(
                    "com.asus.mobilemanager",
                    "com.asus.mobilemanager.autostart.AutoStartActivity",
                ),
                ComponentName(
                    "com.asus.mobilemanager",
                    "com.asus.mobilemanager.powersaver.PowerSaverSettings",
                ),
            )
            "samsung" in m -> listOf(
                ComponentName(
                    "com.samsung.android.lool",
                    "com.samsung.android.sm.ui.battery.BatteryActivity",
                ),
                ComponentName(
                    "com.samsung.android.sm",
                    "com.samsung.android.sm.ui.battery.BatteryActivity",
                ),
            )
            "infinix" in m || "tecno" in m || "itel" in m -> listOf(
                ComponentName(
                    "com.transsion.phonemanager",
                    "com.transsion.phonemanager.module.autostart.AutoStartActivity",
                ),
            )
            else -> emptyList()
        }
    }

    /** Returns true if an OEM Autostart/power screen or fallback App Info screen was launched. */
    fun openAutoStartSettings(context: Context): Boolean {
        val pm = context.packageManager
        for (component in candidateComponents()) {
            val intent = Intent().apply {
                this.component = component
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val resolvable = runCatching {
                pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY).isNotEmpty()
            }.getOrDefault(false)
            if (resolvable) {
                val started = runCatching {
                    context.startActivity(intent)
                    true
                }.getOrDefault(false)
                if (started) return true
            }
        }
        // Fallback: App Info screen (always lets the user toggle Autostart + Battery manually).
        val fallbacks = listOf(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
        )
        return fallbacks.any { intent ->
            runCatching {
                context.startActivity(intent)
                true
            }.getOrDefault(false)
        }
    }
}
