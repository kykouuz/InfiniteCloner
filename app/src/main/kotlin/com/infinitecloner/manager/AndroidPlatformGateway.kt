package com.infinitecloner.manager

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.infinitecloner.core.clone.CloneCrashLogPayload
import com.infinitecloner.core.clone.CloneCrashReadStatus
import com.infinitecloner.core.clone.CloneOrchestrator
import com.infinitecloner.core.clone.ClonePlatformGateway
import com.infinitecloner.core.clone.InstalledSourceApp
import com.infinitecloner.core.runtime.CloneDiagnosticsContract
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class AndroidPlatformGateway(
    private val context: Context,
) : ClonePlatformGateway {

    @Suppress("DEPRECATION")
    override fun listInstalledApps(): List<InstalledSourceApp> {
        val pm = context.packageManager
        val flags = PackageManager.GET_PERMISSIONS or
            PackageManager.GET_SERVICES or
            PackageManager.GET_SIGNING_CERTIFICATES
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
            val certSha256 = if (pkgInfo.packageName.startsWith(CloneOrchestrator.CLONE_PACKAGE_PREFIX)) {
                extractSigningCertSha256(pkgInfo)
            } else {
                null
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
                signingCertificateSha256 = certSha256,
            )
        }
    }

    override fun loadAppIconPng(packageName: String): ByteArray? {
        return runCatching {
            val drawable = context.packageManager.getApplicationIcon(packageName)
            val bitmap = Bitmap.createBitmap(ICON_RENDER_SIZE, ICON_RENDER_SIZE, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                drawable.setBounds(0, 0, ICON_RENDER_SIZE, ICON_RENDER_SIZE)
                drawable.draw(canvas)
                val out = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            } finally {
                bitmap.recycle()
            }
        }.getOrNull()
    }

    override fun canRequestSystemInstalls(): Boolean = context.packageManager.canRequestPackageInstalls()

    override fun openInstallPermissionSettings() {
        val permissionIntent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(permissionIntent)
    }

    override fun requestInstallApk(apkFile: File, clonePackageName: String): Boolean {
        if (!apkFile.isFile) return false
        if (!canRequestSystemInstalls()) {
            openInstallPermissionSettings()
            return false
        }

        val sessionOutcome = runCatching {
            installViaPackageInstallerSession(apkFile, clonePackageName)
        }
        if (sessionOutcome.isSuccess) {
            return sessionOutcome.getOrThrow()
        }

        // Last-resort fallback to ACTION_VIEW installer intent if PackageInstaller session setup fails
        return dispatchViewInstallIntent(apkFile)
    }

    override fun requestUninstallPackage(packageName: String): Boolean {
        val sessionOutcome = runCatching {
            uninstallViaPackageInstaller(packageName)
        }
        if (sessionOutcome.isSuccess) {
            return sessionOutcome.getOrThrow()
        }
        // Fallback opens the interactive system uninstall dialog asynchronously; do not report
        // false-positive completion before the user confirms removal.
        dispatchDeleteIntent(packageName)
        return false
    }

    override fun launchPackage(packageName: String): Boolean {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(launchIntent)
            true
        }.getOrDefault(false)
    }

    override fun openKeepAliveSettings(packageName: String): Boolean {
        return OriginOsSettingsNavigator.openCloneKeepAliveSettings(context, packageName)
    }

    @Suppress("DEPRECATION")
    override fun readCloneCrashSummary(clonePackageName: String): CloneCrashLogPayload? {
        if (!clonePackageName.startsWith(CloneOrchestrator.CLONE_PACKAGE_PREFIX)) return null

        val pm = context.packageManager
        val authority = "$clonePackageName${CloneDiagnosticsContract.AUTHORITY_SUFFIX}"
        val providerInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveContentProvider(authority, PackageManager.ComponentInfoFlags.of(0L))
            } else {
                pm.resolveContentProvider(authority, 0)
            }
        }.getOrNull()
        if (providerInfo == null || !providerInfo.exported) {
            return CloneCrashLogPayload(status = CloneCrashReadStatus.LEGACY_UPGRADE_REQUIRED)
        }

        val appInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(clonePackageName, PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                pm.getApplicationInfo(clonePackageName, 0)
            }
        }.getOrNull()
        if (appInfo != null && (appInfo.flags and ApplicationInfo.FLAG_STOPPED) != 0) {
            // Never-launched or force-stopped clone: avoid waking a :diagnostics process unnecessarily
            return CloneCrashLogPayload(status = CloneCrashReadStatus.NO_CRASH_RECORDED)
        }

        return try {
            val uri = Uri.parse("content://$authority")
            val bundle = context.contentResolver.call(
                uri,
                CloneDiagnosticsContract.METHOD_READ_LATEST_CRASH,
                null,
                null,
            ) ?: return CloneCrashLogPayload(status = CloneCrashReadStatus.NO_CRASH_RECORDED)
            if (!bundle.getBoolean(CloneDiagnosticsContract.EXTRA_HAS_CRASH, false)) {
                return CloneCrashLogPayload(status = CloneCrashReadStatus.NO_CRASH_RECORDED)
            }
            val summary = bundle.getString(CloneDiagnosticsContract.EXTRA_SANITIZED_SUMMARY)
                ?.takeIf { it.isNotBlank() }
                ?: return CloneCrashLogPayload(status = CloneCrashReadStatus.NO_CRASH_RECORDED)
            val recordedAt = bundle.getLong(CloneDiagnosticsContract.EXTRA_RECORDED_AT_MS, 0L)
                .takeIf { it > 0L }
            CloneCrashLogPayload(
                rawSummary = summary,
                recordedAtEpochMs = recordedAt,
                status = CloneCrashReadStatus.CRASH_FOUND,
            )
        } catch (_: SecurityException) {
            CloneCrashLogPayload(status = CloneCrashReadStatus.LEGACY_UPGRADE_REQUIRED)
        } catch (_: Exception) {
            CloneCrashLogPayload(status = CloneCrashReadStatus.READ_FAILED)
        }
    }

    private fun extractSigningCertSha256(pkgInfo: PackageInfo): String? {
        val signingInfo = pkgInfo.signingInfo ?: return null
        val signer = if (signingInfo.hasMultipleSigners()) {
            signingInfo.apkContentsSigners?.firstOrNull()
        } else {
            signingInfo.signingCertificateHistory?.lastOrNull()
                ?: signingInfo.apkContentsSigners?.firstOrNull()
        } ?: return null
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-256").digest(signer.toByteArray())
            digest.joinToString("") { "%02x".format(it) }
        }.getOrNull()
    }

    private fun uninstallViaPackageInstaller(packageName: String): Boolean {
        val packageInstaller = context.packageManager.packageInstaller
        val token = UUID.randomUUID().toString()
        val pendingHandle = SystemInstallResultReceiver.registerPending(token)
        try {
            val pendingIntent = createSystemCallbackPendingIntent(token)
            packageInstaller.uninstall(packageName, pendingIntent.intentSender)
            return pendingHandle.await(USER_INSTALL_TIMEOUT_SECONDS)
        } finally {
            SystemInstallResultReceiver.unregisterPending(token)
        }
    }

    private fun dispatchDeleteIntent(packageName: String) {
        val deleteIntent = Intent(Intent.ACTION_DELETE, Uri.parse("package:$packageName")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(deleteIntent) }
    }

    private fun installViaPackageInstallerSession(apkFile: File, clonePackageName: String): Boolean {
        val packageInstaller = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(clonePackageName)
            setSize(apkFile.length())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }

        val token = UUID.randomUUID().toString()
        val pendingHandle = SystemInstallResultReceiver.registerPending(token)
        var sessionId = -1
        try {
            sessionId = packageInstaller.createSession(params)
            packageInstaller.openSession(sessionId).use { session ->
                session.openWrite("base.apk", 0L, apkFile.length()).use { out ->
                    apkFile.inputStream().use { input ->
                        input.copyTo(out)
                    }
                    session.fsync(out)
                }

                val pendingIntent = createSystemCallbackPendingIntent(token)
                session.commit(pendingIntent.intentSender)
            }
            return pendingHandle.await(USER_INSTALL_TIMEOUT_SECONDS)
        } catch (err: Exception) {
            if (sessionId != -1) {
                runCatching { packageInstaller.abandonSession(sessionId) }
            }
            throw err
        } finally {
            SystemInstallResultReceiver.unregisterPending(token)
        }
    }

    private fun createSystemCallbackPendingIntent(token: String): PendingIntent {
        val callbackIntent = Intent(context, SystemInstallResultReceiver::class.java).apply {
            action = SystemInstallResultReceiver.ACTION_INSTALL_RESULT
            putExtra(SystemInstallResultReceiver.EXTRA_SESSION_TOKEN, token)
        }
        val mutableFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE
        } else {
            0
        }
        return PendingIntent.getBroadcast(
            context,
            requestCodeSeq.incrementAndGet(),
            callbackIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag,
        )
    }

    private fun dispatchViewInstallIntent(apkFile: File): Boolean {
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

    companion object {
        private const val ICON_RENDER_SIZE = 192
        private const val USER_INSTALL_TIMEOUT_SECONDS = 180L
        private val requestCodeSeq = AtomicInteger(2000)
    }
}
