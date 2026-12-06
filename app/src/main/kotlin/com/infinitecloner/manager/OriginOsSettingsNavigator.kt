package com.infinitecloner.manager

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings

internal object OriginOsSettingsNavigator {

    fun isVivoOriginOsDevice(): Boolean {
        val manufacturer = Build.MANUFACTURER.orEmpty().lowercase()
        val brand = Build.BRAND.orEmpty().lowercase()
        return manufacturer.contains("vivo") ||
            manufacturer.contains("iqoo") ||
            brand.contains("vivo") ||
            brand.contains("iqoo")
    }

    /**
     * Opens the exact independent clone package's keep-alive / permissions settings screen.
     * On vivo OriginOS 5, tries the per-package app battery settings intent if exported by the ROM,
     * then opens the package's Android App Details screen (which directly hosts「耗电 → 允许后台高耗电」
     * and「权限 → 自启动/相机/定位」for that specific clone).
     */
    fun openCloneKeepAliveSettings(context: Context, clonePackageName: String): Boolean {
        val perAppBatteryIntent = Intent(
            "android.settings.APP_BATTERY_SETTINGS",
            Uri.parse("package:$clonePackageName"),
        )
        if (isExportedAndResolvable(context.packageManager, perAppBatteryIntent)) {
            if (context !is Activity) {
                perAppBatteryIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (tryStartActivity(context, perAppBatteryIntent)) {
                return true
            }
        }
        return tryStartActivity(context, buildAppDetailsIntent(context, clonePackageName))
    }

    /**
     * Launches vivo OriginOS / iQOO dedicated background high-power management or autostart
     * settings when exported by the firmware. Exposed directly in the manager UI on vivo devices.
     */
    fun openOriginOsPowerSettings(context: Context): Boolean {
        if (!isVivoOriginOsDevice()) return false
        val candidates = listOf(
            Intent().apply {
                component = ComponentName(
                    "com.vivo.abe",
                    "com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity",
                )
            },
            Intent().apply {
                component = ComponentName(
                    "com.iqoo.powersaving",
                    "com.iqoo.powersaving.PowerSavingManagerActivity",
                )
            },
            Intent().apply {
                component = ComponentName(
                    "com.iqoo.secure",
                    "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager",
                )
            },
        )
        for (candidate in candidates) {
            if (isExportedAndResolvable(context.packageManager, candidate)) {
                if (context !is Activity) {
                    candidate.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (tryStartActivity(context, candidate)) {
                    return true
                }
            }
        }
        return false
    }

    private fun buildAppDetailsIntent(context: Context, packageName: String): Intent {
        return Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$packageName"),
        ).apply {
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun isExportedAndResolvable(pm: PackageManager, intent: Intent): Boolean {
        val resolved = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                pm.resolveActivity(intent, 0)
            }
        }.getOrNull() ?: return false
        return resolved.activityInfo?.exported == true
    }

    private fun tryStartActivity(context: Context, intent: Intent): Boolean {
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}
