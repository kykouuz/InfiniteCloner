package com.infinitecloner.manager

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.infinitecloner.core.clone.CloneCrashLogPayload
import com.infinitecloner.core.clone.CloneCrashReadStatus
import com.infinitecloner.core.clone.CloneOrchestrator
import com.infinitecloner.core.clone.ClonePlatformGateway
import com.infinitecloner.core.clone.InstallMode
import com.infinitecloner.core.clone.InstallOutcome
import com.infinitecloner.core.clone.InstalledPackageFingerprint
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

    private val operationMonitor = PackageOperationMonitor()

    override fun listInstalledApps(): List<InstalledSourceApp> {
        return InstalledPackageScanner.scan(AndroidInstalledPackageDataSource(context.packageManager))
    }

    override fun listPackageFingerprints(): List<InstalledPackageFingerprint> {
        return InstalledPackageScanner.collectFingerprints(AndroidInstalledPackageDataSource(context.packageManager))
    }

    override fun loadInstalledAppsByPackageNames(packageNames: Set<String>): List<InstalledSourceApp> {
        return InstalledPackageScanner.scanSelected(AndroidInstalledPackageDataSource(context.packageManager), packageNames)
    }

    override fun isPackageInstalled(packageName: String): Boolean {
        return queryPackageSnapshot(packageName).isInstalled
    }

    private inner class AndroidInstalledPackageDataSource(
        private val pm: PackageManager,
    ) : InstalledPackageDataSource {

        @Suppress("DEPRECATION")
        override fun queryLauncherPackageNames(): Set<String> {
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolveInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                pm.queryIntentActivities(launcherIntent, 0)
            }
            return resolveInfos.mapNotNullTo(HashSet()) { it.activityInfo?.packageName }
        }

        @Suppress("DEPRECATION")
        override fun listLightweightPackages(): List<LightweightInstalledPackage> {
            val packages = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
            } else {
                pm.getInstalledPackages(0)
            }
            return packages.mapNotNull { it.toLightweightPackage() }
        }

        override fun loadPackageDetails(
            packageName: String,
            includeSigningCert: Boolean,
        ): DetailedInstalledPackage? {
            val pkgInfo = queryPackageInfoWithDetails(packageName, includeSigningCert) ?: return null
            return pkgInfo.toDetailedPackage(includeSigningCert)
        }

        @Suppress("DEPRECATION")
        override fun loadInstalledPackage(
            packageName: String,
            includeSigningCert: Boolean,
        ): InstalledSourceApp? {
            val pkgInfo = queryPackageInfoWithDetails(packageName, includeSigningCert) ?: return null
            val lightweight = pkgInfo.toLightweightPackage() ?: return null
            val sourceDir = lightweight.sourceDir ?: return null
            val isClone = packageName.startsWith(CloneOrchestrator.CLONE_PACKAGE_PREFIX)
            if (!isClone) {
                if (lightweight.isSystemFlagSet || CloneOrchestrator.isInfiniteClonerPackage(packageName)) {
                    return null
                }
                val launcherIntent = Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setPackage(packageName)
                val activities = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0L))
                } else {
                    pm.queryIntentActivities(launcherIntent, 0)
                }
                if (activities.isEmpty()) return null
            }
            val details = pkgInfo.toDetailedPackage(includeSigningCert) ?: return null
            return InstalledSourceApp(
                packageName = packageName,
                displayName = details.displayName,
                versionName = lightweight.versionName,
                versionCode = lightweight.versionCode,
                baseApkPath = File(sourceDir),
                splitApkPaths = lightweight.splitSourceDirs.map(::File),
                requestedPermissions = details.requestedPermissions,
                foregroundServiceTypes = details.foregroundServiceTypes,
                isSystemApp = false,
                signingCertificateSha256 = details.signingCertificateSha256,
                lastUpdateTimeMs = lightweight.lastUpdateTimeMs,
            )
        }

        @Suppress("DEPRECATION")
        private fun queryPackageInfoWithDetails(
            packageName: String,
            includeSigningCert: Boolean,
        ): PackageInfo? {
            var flags = PackageManager.GET_PERMISSIONS or PackageManager.GET_SERVICES
            if (includeSigningCert) {
                flags = flags or PackageManager.GET_SIGNING_CERTIFICATES
            }
            return runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
                } else {
                    pm.getPackageInfo(packageName, flags)
                }
            }.getOrNull()
        }

        @Suppress("DEPRECATION")
        private fun PackageInfo.toLightweightPackage(): LightweightInstalledPackage? {
            val appInfo = applicationInfo ?: return null
            return LightweightInstalledPackage(
                packageName = packageName,
                versionName = versionName ?: "",
                versionCode = longVersionCode,
                sourceDir = appInfo.sourceDir,
                splitSourceDirs = appInfo.splitSourceDirs?.toList().orEmpty(),
                isSystemFlagSet = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
                lastUpdateTimeMs = lastUpdateTime,
            )
        }

        @Suppress("DEPRECATION")
        private fun PackageInfo.toDetailedPackage(includeSigningCert: Boolean): DetailedInstalledPackage? {
            val appInfo = applicationInfo ?: return null
            val label = runCatching { appInfo.loadLabel(pm).toString() }.getOrDefault(packageName)
            val fgsMask = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                services.orEmpty().fold(0) { acc, svc ->
                    val svcType = svc.foregroundServiceType
                    if (svcType > 0) acc or svcType else acc
                }
            } else {
                0
            }
            val certSha256 = if (includeSigningCert) extractSigningCertSha256(this) else null
            return DetailedInstalledPackage(
                displayName = label,
                requestedPermissions = requestedPermissions?.toList().orEmpty(),
                foregroundServiceTypes = fgsMask,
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

    override fun requestInstallApk(apkFile: File, clonePackageName: String): Boolean =
        requestInstallApkOutcome(apkFile, clonePackageName).succeeded

    override fun requestInstallApkOutcome(apkFile: File, clonePackageName: String): InstallOutcome {
        if (!apkFile.isFile) {
            return InstallOutcome(
                succeeded = false,
                mode = InstallMode.SYSTEM_INSTALLER,
                message = "安装包不存在：${apkFile.name}",
            )
        }
        if (!canRequestSystemInstalls()) {
            openInstallPermissionSettings()
            return InstallOutcome(
                succeeded = false,
                mode = InstallMode.SYSTEM_INSTALLER,
                message = "请先授予「安装未知应用」权限",
            )
        }

        val sessionOutcome = runCatching {
            installViaPackageInstallerSession(apkFile, clonePackageName)
        }
        if (sessionOutcome.isSuccess) {
            return sessionOutcome.getOrThrow()
        }

        // Last-resort fallback to ACTION_VIEW installer intent if PackageInstaller session setup fails
        return dispatchViewInstallIntent(apkFile, clonePackageName)
    }

    override fun requestUninstallPackage(packageName: String): Boolean =
        requestUninstallPackageOutcome(packageName).succeeded

    override fun requestUninstallPackageOutcome(packageName: String): InstallOutcome {
        if (!queryPackageSnapshot(packageName).isInstalled) {
            return InstallOutcome(
                succeeded = true,
                mode = InstallMode.SYSTEM_INSTALLER,
            )
        }
        val sessionOutcome = runCatching {
            uninstallViaPackageInstaller(packageName)
        }
        if (sessionOutcome.isSuccess) {
            return sessionOutcome.getOrThrow()
        }
        // Fallback opens the interactive system uninstall dialog and monitors removal + foreground return.
        return dispatchDeleteIntent(packageName)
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

    private fun uninstallViaPackageInstaller(packageName: String): InstallOutcome {
        val packageInstaller = context.packageManager.packageInstaller
        val token = UUID.randomUUID().toString()
        return runMonitoredPackageOperation(
            type = PackageOperationType.UNINSTALL,
            targetPackageName = packageName,
            callbackToken = token,
        ) {
            val pendingIntent = createSystemCallbackPendingIntent(token)
            packageInstaller.uninstall(packageName, pendingIntent.intentSender)
            true
        }
    }

    private fun dispatchDeleteIntent(packageName: String): InstallOutcome {
        val deleteIntent = Intent(Intent.ACTION_DELETE, Uri.parse("package:$packageName")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return dispatchMonitoredActivityIntent(
            type = PackageOperationType.UNINSTALL,
            targetPackageName = packageName,
            intent = deleteIntent,
        )
    }

    private fun installViaPackageInstallerSession(apkFile: File, clonePackageName: String): InstallOutcome {
        val packageInstaller = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(clonePackageName)
            setSize(apkFile.length())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }

        val token = UUID.randomUUID().toString()
        var sessionId = -1
        val outcome = try {
            runMonitoredPackageOperation(
                type = PackageOperationType.INSTALL,
                targetPackageName = clonePackageName,
                callbackToken = token,
            ) {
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
                true
            }
        } catch (err: Exception) {
            if (sessionId != -1) {
                runCatching { packageInstaller.abandonSession(sessionId) }
            }
            throw err
        }

        if (!outcome.succeeded && sessionId != -1) {
            runCatching { packageInstaller.abandonSession(sessionId) }
        }
        return outcome
    }

    private fun runMonitoredPackageOperation(
        type: PackageOperationType,
        targetPackageName: String,
        callbackToken: String? = null,
        dispatch: (MonitorSessionControl) -> Boolean,
    ): InstallOutcome {
        val appContext = context.applicationContext ?: context
        val baselinePackage = queryPackageSnapshot(targetPackageName)
        val baselineForeground = AppForegroundTracker.snapshot()
        var receiver: BroadcastReceiver? = null
        var fgSubscription: AutoCloseable? = null

        val monitorOutcome = try {
            operationMonitor.awaitOperation(
                type = type,
                baselinePackage = baselinePackage,
                baselineForeground = baselineForeground,
                readPackageSnapshot = { queryPackageSnapshot(targetPackageName) },
                readForegroundState = { AppForegroundTracker.snapshot() },
                dispatchOperation = { session ->
                    if (callbackToken != null) {
                        SystemInstallResultReceiver.registerPending(callbackToken, session)
                    }
                    fgSubscription = AppForegroundTracker.addListener { session.notifyForegroundChanged() }
                    receiver = registerPackageChangeReceiver(appContext, targetPackageName, type, session)
                    dispatch(session)
                },
            )
        } finally {
            if (callbackToken != null) {
                SystemInstallResultReceiver.unregisterPending(callbackToken)
            }
            fgSubscription?.let { runCatching { it.close() } }
            receiver?.let { runCatching { appContext.unregisterReceiver(it) } }
        }

        return when (monitorOutcome.status) {
            PackageMonitorStatus.SUCCEEDED -> InstallOutcome(
                succeeded = true,
                mode = InstallMode.SYSTEM_INSTALLER,
            )

            PackageMonitorStatus.CANCELLED -> InstallOutcome(
                succeeded = false,
                mode = InstallMode.SYSTEM_INSTALLER,
                message = monitorOutcome.message ?: "用户已取消操作",
                cancelled = true,
            )

            PackageMonitorStatus.TIMED_OUT, PackageMonitorStatus.FAILED -> InstallOutcome(
                succeeded = false,
                mode = InstallMode.SYSTEM_INSTALLER,
                message = monitorOutcome.message ?: "系统操作未完成",
                cancelled = false,
            )
        }
    }

    private fun registerPackageChangeReceiver(
        appContext: Context,
        targetPackageName: String,
        type: PackageOperationType,
        session: MonitorSessionControl,
    ): BroadcastReceiver {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                val pkg = intent.data?.schemeSpecificPart ?: return
                if (pkg != targetPackageName) return

                when (type) {
                    PackageOperationType.UNINSTALL -> {
                        val isReplacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
                        if (action == Intent.ACTION_PACKAGE_FULLY_REMOVED ||
                            (action == Intent.ACTION_PACKAGE_REMOVED && !isReplacing)
                        ) {
                            session.notifyPackageRemovedBroadcast()
                        }
                    }

                    PackageOperationType.INSTALL -> {
                        if (action == Intent.ACTION_PACKAGE_ADDED ||
                            action == Intent.ACTION_PACKAGE_REPLACED
                        ) {
                            session.notifyPackageUpdatedBroadcast()
                        }
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED)
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        ContextCompat.registerReceiver(appContext, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        return receiver
    }

    @Suppress("DEPRECATION")
    private fun queryPackageSnapshot(packageName: String): PackageSnapshot {
        val info = runCatching {
            val pm = context.packageManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                pm.getPackageInfo(packageName, 0)
            }
        }.getOrNull() ?: return PackageSnapshot(isInstalled = false)
        return PackageSnapshot(
            isInstalled = true,
            lastUpdateTimeMs = info.lastUpdateTime,
            versionCode = info.longVersionCode,
        )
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

    private fun dispatchViewInstallIntent(apkFile: File, clonePackageName: String): InstallOutcome {
        val apkUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile,
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return dispatchMonitoredActivityIntent(
            type = PackageOperationType.INSTALL,
            targetPackageName = clonePackageName,
            intent = installIntent,
        )
    }

    private fun dispatchMonitoredActivityIntent(
        type: PackageOperationType,
        targetPackageName: String,
        intent: Intent,
    ): InstallOutcome {
        val token = UUID.randomUUID().toString()
        return runMonitoredPackageOperation(
            type = type,
            targetPackageName = targetPackageName,
            callbackToken = token,
        ) { session ->
            SystemInstallResultReceiver.launchOrDeferConfirmUi(
                token = token,
                confirmIntent = intent,
                sessionControl = session,
            )
        }
    }

    companion object {
        private const val ICON_RENDER_SIZE = 192
        private val requestCodeSeq = AtomicInteger(2000)
    }
}
