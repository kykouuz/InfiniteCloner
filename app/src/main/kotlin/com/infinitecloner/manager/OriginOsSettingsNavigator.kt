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
     * Opens the exact independent clone package's Android App Details screen, which on
     * vivo OriginOS 5 & Android 15 directly hosts「耗电 → 允许后台高耗电」「权限 → 自启动/相机/定位」and「通知管理」.
     */
    fun openCloneKeepAliveSettings(context: Context, clonePackageName: String): Boolean {
        val detailsIntent = buildAppDetailsIntent(context, clonePackageName)
        if (tryStartActivity(context, detailsIntent)) {
            return true
        }
        return openOriginOsPowerSettings(context, clonePackageName)
    }

    /**
     * Attempts to launch vivo OriginOS / iQOO dedicated background high-power management
     * or autostart management activities when exported by the firmware, gracefully falling
     * back to the clone's per-package system settings page.
     */
    fun openOriginOsPowerSettings(context: Context, clonePackageName: String? = null): Boolean {
        if (isVivoOriginOsDevice()) {
            val candidates = buildList {
                if (!clonePackageName.isNullOrBlank()) {
                    add(
                        Intent().apply {
                            component = ComponentName(
                                "com.vivo.permissionmanager",
                                "com.vivo.permissionmanager.activity.SoftPermissionDetailActivity",
                            )
                            putExtra("packagename", clonePackageName)
                            putExtra("package", clonePackageName)
                        },
                    )
                }
                add(
                    Intent().apply {
                        component = ComponentName(
                            "com.vivo.abe",
                            "com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity",
                        )
                        if (!clonePackageName.isNullOrBlank()) {
                            putExtra("packagename", clonePackageName)
                            putExtra("package", clonePackageName)
                        }
                    },
                )
                add(
                    Intent().apply {
                        component = ComponentName(
                            "com.iqoo.powersaving",
                            "com.iqoo.powersaving.PowerSavingManagerActivity",
                        )
                    },
                )
                add(
                    Intent().apply {
                        component = ComponentName(
                            "com.iqoo.secure",
                            "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager",
                        )
                    },
                )
            }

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
        }

        if (!clonePackageName.isNullOrBlank()) {
            return tryStartActivity(context, buildAppDetailsIntent(context, clonePackageName))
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
