package com.infinitecloner.manager

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.infinitecloner.core.clone.ClonePlatformGateway
import com.infinitecloner.core.clone.InstalledSourceApp
import java.io.File

class AndroidPlatformGateway(
    private val context: Context,
) : ClonePlatformGateway {

    @Suppress("DEPRECATION")
    override fun listInstalledApps(): List<InstalledSourceApp> {
        val pm = context.packageManager
        val flags = PackageManager.GET_PERMISSIONS or PackageManager.GET_SERVICES
        val packages = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            pm.getInstalledPackages(flags)
        }

        return packages.mapNotNull { pkgInfo ->
            val appInfo = pkgInfo.applicationInfo ?: return@mapNotNull null
            val sourceDir = appInfo.sourceDir ?: return@mapNotNull null
            val hasLaunchIntent = pm.getLaunchIntentForPackage(pkgInfo.packageName) != null
            val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 || !hasLaunchIntent

            val label = runCatching { appInfo.loadLabel(pm).toString() }.getOrDefault(pkgInfo.packageName)
            val fgsMask = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                pkgInfo.services.orEmpty().fold(0) { acc, svc ->
                    val svcType = svc.foregroundServiceType
                    if (svcType > 0) acc or svcType else acc
                }
            } else {
                0
            }

            InstalledSourceApp(
                packageName = pkgInfo.packageName,
                displayName = label,
                versionName = pkgInfo.versionName ?: "",
                versionCode = pkgInfo.longVersionCode,
                baseApkPath = File(sourceDir),
                splitApkPaths = appInfo.splitSourceDirs?.map(::File).orEmpty(),
                requestedPermissions = pkgInfo.requestedPermissions?.toList().orEmpty(),
                foregroundServiceTypes = fgsMask,
                isSystemApp = isSystem,
            )
        }
    }

    override fun requestInstallApk(apkFile: File, clonePackageName: String): Boolean {
        if (!apkFile.isFile) return false
        if (!context.packageManager.canRequestPackageInstalls()) {
            val permissionIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(permissionIntent)
            return false
        }

        val apkUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile,
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
        return true
    }
}
