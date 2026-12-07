package com.infinitecloner.core.clone

import com.infinitecloner.core.runtime.VirtualDeviceProfile
import java.io.File

enum class AbiCompatibility {
    COMPATIBLE,
    INCOMPATIBLE_32BIT_ONLY,
}

data class InstalledPackageFingerprint(
    val packageName: String,
    val versionCode: Long,
    val lastUpdateTimeMs: Long,
)

data class InstalledSourceApp(
    val packageName: String,
    val displayName: String,
    val versionName: String,
    val versionCode: Long,
    val baseApkPath: File,
    val splitApkPaths: List<File> = emptyList(),
    val requestedPermissions: List<String> = emptyList(),
    val foregroundServiceTypes: Int = 0,
    val isSystemApp: Boolean = false,
    val signingCertificateSha256: String? = null,
    val lastUpdateTimeMs: Long = 0L,
)

data class SourceAppCatalogItem(
    val packageName: String,
    val displayName: String,
    val versionName: String,
    val versionCode: Long,
    val abiCompatibility: AbiCompatibility,
    val incompatibilityReason: String? = null,
    val canCreateClone: Boolean = abiCompatibility == AbiCompatibility.COMPATIBLE,
    val splitApkCount: Int = 0,
    val installedCloneCount: Int = 0,
    val lastUpdateTimeMs: Long = 0L,
)

enum class ShizukuStatus {
    READY,
    PERMISSION_REQUIRED,
    NOT_RUNNING,
    NOT_INSTALLED,
}

enum class InstallMode {
    SHIZUKU_SILENT,
    SYSTEM_INSTALLER,
}

data class InstallOutcome(
    val succeeded: Boolean,
    val mode: InstallMode,
    val message: String? = null,
    val requiresFallback: Boolean = false,
    val cancelled: Boolean = false,
)

data class CloneCreationResult(
    val sourcePackageName: String,
    val clonePackageName: String,
    val slotNumber: Int,
    val displayName: String,
    val apkFile: File,
    val signingCertificateSha256: String,
    val installDispatched: Boolean,
    val virtualDeviceProfile: VirtualDeviceProfile,
    val remark: String? = null,
    val installMode: InstallMode = InstallMode.SYSTEM_INSTALLER,
)

data class BatchCloneRequest(
    val sourcePackageName: String,
    val count: Int,
    val remark: String? = null,
)

enum class BatchCloneStage {
    BUILDING_APK,
    INSTALLING,
    COMPLETED_ITEM,
    FAILED_ITEM,
}

data class BatchCloneProgress(
    val currentIndex: Int,
    val totalCount: Int,
    val slotNumber: Int,
    val cloneDisplayName: String,
    val stage: BatchCloneStage,
    val installMode: InstallMode,
    val message: String,
)

data class BatchCloneItemResult(
    val slotNumber: Int,
    val clonePackageName: String,
    val displayName: String,
    val remark: String?,
    val result: CloneCreationResult?,
    val installMode: InstallMode,
    val installSucceeded: Boolean,
    val errorMessage: String? = null,
    val cancelled: Boolean = false,
)

data class BatchCloneResult(
    val sourcePackageName: String,
    val requestedCount: Int,
    val allocatedSlots: List<Int>,
    val items: List<BatchCloneItemResult>,
    val installModeUsed: InstallMode,
    val fellBackToSystemInstaller: Boolean = false,
    val cancelled: Boolean = false,
) {
    val succeededCount: Int get() = items.count { it.installSucceeded }
    val failedCount: Int get() = items.size - succeededCount
    val abortedCount: Int get() = (requestedCount - items.size).coerceAtLeast(0)
    val uncompletedCount: Int get() = (requestedCount - succeededCount).coerceAtLeast(0)
}

enum class CloneVersionSyncStatus {
    SYNCED,
    AUTO_HOT_SYNCED,
    NEEDS_OVERLAY_UPGRADE,
    SOURCE_MISSING,
}

data class CloneManifestCapabilities(
    val requestedPermissions: List<String> = emptyList(),
    val foregroundServiceTypes: Int = 0,
)

data class InstalledCloneInfo(
    val sourcePackageName: String,
    val sourceDisplayName: String,
    val clonePackageName: String,
    val displayName: String,
    val slotNumber: Int,
    val remark: String?,
    val seedVersion: Int,
    val builtForSourceVersionCode: Long,
    val currentSourceVersionCode: Long?,
    val currentSourceVersionName: String?,
    val virtualDeviceProfile: VirtualDeviceProfile?,
    val profileDigest: String,
    val syncStatus: CloneVersionSyncStatus,
    val addedPermissions: List<String> = emptyList(),
    val addedForegroundServiceTypes: Int = 0,
    val cloneVersionCode: Long = 0L,
    val lastUpdateTimeMs: Long = 0L,
    val installedCapabilities: CloneManifestCapabilities? = null,
)

data class InstalledCloneGroup(
    val sourcePackageName: String,
    val sourceDisplayName: String,
    val sourceVersionName: String?,
    val sourceVersionCode: Long?,
    val isSourceInstalled: Boolean,
    val clones: List<InstalledCloneInfo>,
    val needsOverlayUpgrade: Boolean,
    val hasVersionUpdate: Boolean,
    val pendingUpgradeCount: Int,
    val sourceLastUpdateTimeMs: Long? = null,
)

data class WorkspaceCacheDelta(
    val signingCertificateSha256: String,
    val upsertedSourceApps: List<SourceAppCatalogItem> = emptyList(),
    val removedSourcePackages: Set<String> = emptySet(),
    val upsertedCloneGroups: List<InstalledCloneGroup> = emptyList(),
    val removedCloneGroupPackages: Set<String> = emptySet(),
    val removedClonePackages: Set<String> = emptySet(),
)

interface WorkspaceSnapshotCache {
    fun readSnapshot(): ManagerWorkspaceSnapshot?
    fun replaceSnapshot(snapshot: ManagerWorkspaceSnapshot)
    fun applyDelta(delta: WorkspaceCacheDelta, fallbackSnapshot: ManagerWorkspaceSnapshot) {
        replaceSnapshot(fallbackSnapshot)
    }
    fun clear()
}

enum class WorkspaceSyncOutcomeKind {
    UNCHANGED,
    INCREMENTAL_UPDATED,
    FULL_REBUILT,
}

data class WorkspaceSyncResult(
    val snapshot: ManagerWorkspaceSnapshot,
    val outcome: WorkspaceSyncOutcomeKind,
    val changedPackageCount: Int = 0,
    val removedPackageCount: Int = 0,
)

data class ManagerWorkspaceSnapshot(
    val signingCertificateSha256: String,
    val cloneGroups: List<InstalledCloneGroup>,
    val sourceApps: List<SourceAppCatalogItem>,
)

enum class DataClearMode {
    SHIZUKU_PM_CLEAR,
    DEFERRED_SELF_WIPE,
    NONE,
}

data class CloneOperationResult(
    val sourcePackageName: String,
    val clonePackageName: String,
    val slotNumber: Int,
    val displayName: String,
    val remark: String?,
    val apkFile: File?,
    val signingCertificateSha256: String?,
    val virtualDeviceProfile: VirtualDeviceProfile?,
    val previousVirtualDeviceProfile: VirtualDeviceProfile? = null,
    val seedVersion: Int,
    val installMode: InstallMode,
    val succeeded: Boolean,
    val dataClearMode: DataClearMode = DataClearMode.NONE,
    val errorMessage: String? = null,
    val cancelled: Boolean = false,
)

enum class BatchLifecycleOperation {
    OVERLAY_UPGRADE,
    UNINSTALL,
}

enum class BatchLifecycleStage {
    PROCESSING,
    COMPLETED_ITEM,
    FAILED_ITEM,
}

data class BatchLifecycleProgress(
    val operation: BatchLifecycleOperation,
    val currentIndex: Int,
    val totalCount: Int,
    val slotNumber: Int,
    val clonePackageName: String,
    val cloneDisplayName: String,
    val stage: BatchLifecycleStage,
    val installMode: InstallMode,
    val message: String,
)

data class BatchUpgradeResult(
    val sourcePackageName: String,
    val totalCount: Int,
    val items: List<CloneOperationResult>,
    val installModeUsed: InstallMode,
    val fellBackToSystemInstaller: Boolean = false,
    val cancelled: Boolean = false,
) {
    val succeededCount: Int get() = items.count { it.succeeded }
    val failedCount: Int get() = items.size - succeededCount
    val abortedCount: Int get() = (totalCount - items.size).coerceAtLeast(0)
    val uncompletedCount: Int get() = (totalCount - succeededCount).coerceAtLeast(0)
}

data class UninstallItemResult(
    val clonePackageName: String,
    val slotNumber: Int,
    val displayName: String,
    val executionMode: InstallMode,
    val succeeded: Boolean,
    val errorMessage: String? = null,
    val cancelled: Boolean = false,
)

data class BatchUninstallResult(
    val sourcePackageName: String,
    val totalCount: Int,
    val items: List<UninstallItemResult>,
    val executionModeUsed: InstallMode,
    val fellBackToSystemUninstaller: Boolean = false,
    val cancelled: Boolean = false,
) {
    val succeededCount: Int get() = items.count { it.succeeded }
    val failedCount: Int get() = items.size - succeededCount
    val abortedCount: Int get() = (totalCount - items.size).coerceAtLeast(0)
    val uncompletedCount: Int get() = (totalCount - succeededCount).coerceAtLeast(0)
}

data class SigningKeySummary(
    val sha256Fingerprint: String,
    val formattedSha256Fingerprint: String,
    val shortFingerprint: String,
    val subjectDn: String,
    val notBeforeEpochMs: Long,
    val notAfterEpochMs: Long,
)

enum class SigningKeyBackupError {
    EMPTY_PASSPHRASE,
    WEAK_PASSPHRASE,
    INVALID_FORMAT,
    UNSUPPORTED_VERSION,
    WRONG_PASSPHRASE_OR_CORRUPTED,
    CORRUPTED_KEY_MATERIAL,
    STORAGE_ERROR,
}

data class SigningKeyExportResult(
    val succeeded: Boolean,
    val backupBytes: ByteArray? = null,
    val sha256Fingerprint: String? = null,
    val suggestedFileName: String? = null,
    val errorCode: SigningKeyBackupError? = null,
    val errorMessage: String? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SigningKeyExportResult) return false
        return succeeded == other.succeeded &&
            backupBytes.contentEquals(other.backupBytes) &&
            sha256Fingerprint == other.sha256Fingerprint &&
            suggestedFileName == other.suggestedFileName &&
            errorCode == other.errorCode &&
            errorMessage == other.errorMessage
    }

    override fun hashCode(): Int {
        var result = succeeded.hashCode()
        result = 31 * result + (backupBytes?.contentHashCode() ?: 0)
        result = 31 * result + (sha256Fingerprint?.hashCode() ?: 0)
        result = 31 * result + (suggestedFileName?.hashCode() ?: 0)
        result = 31 * result + (errorCode?.hashCode() ?: 0)
        result = 31 * result + (errorMessage?.hashCode() ?: 0)
        return result
    }
}

data class SigningKeyImportResult(
    val succeeded: Boolean,
    val previousSha256Fingerprint: String,
    val activeSha256Fingerprint: String,
    val keyChanged: Boolean,
    val errorCode: SigningKeyBackupError? = null,
    val errorMessage: String? = null,
)

data class SigningKeyCompatibilitySummary(
    val activeKey: SigningKeySummary,
    val totalInstalledClones: Int,
    val matchingSignatureCloneCount: Int,
    val mismatchedSignatureClonePackages: List<String>,
)

enum class CloneCrashReadStatus {
    CRASH_FOUND,
    NO_CRASH_RECORDED,
    LEGACY_UPGRADE_REQUIRED,
    READ_FAILED,
}

data class CloneCrashLogPayload(
    val rawSummary: String? = null,
    val recordedAtEpochMs: Long? = null,
    val status: CloneCrashReadStatus = if (rawSummary.isNullOrBlank()) {
        CloneCrashReadStatus.NO_CRASH_RECORDED
    } else {
        CloneCrashReadStatus.CRASH_FOUND
    },
)

data class DiagnosticEnvironmentInfo(
    val appVersionName: String,
    val appVersionCode: Long,
    val androidRelease: String,
    val androidSdkInt: Int,
    val deviceManufacturer: String,
    val deviceModel: String,
    val supportedAbis: List<String>,
    val isOriginOsDevice: Boolean = false,
)

data class CloneCrashDiagnosticItem(
    val clonePackageName: String,
    val cloneDisplayName: String,
    val sourcePackageName: String,
    val sourceDisplayName: String,
    val slotNumber: Int,
    val signatureMatchesManager: Boolean?,
    val sanitizedCrashSummary: String?,
    val crashRecordedAtEpochMs: Long? = null,
    val crashReadStatus: CloneCrashReadStatus = if (sanitizedCrashSummary != null) {
        CloneCrashReadStatus.CRASH_FOUND
    } else {
        CloneCrashReadStatus.NO_CRASH_RECORDED
    },
)

data class DiagnosticsReport(
    val generatedAtEpochMs: Long,
    val environment: DiagnosticEnvironmentInfo,
    val signingKeySummary: SigningKeySummary,
    val shizukuStatus: ShizukuStatus,
    val totalInstalledClones: Int,
    val matchingSignatureCloneCount: Int,
    val mismatchedSignatureCloneCount: Int,
    val cloneDiagnostics: List<CloneCrashDiagnosticItem>,
    val crashCount: Int,
    val copyableSanitizedText: String,
)

class IncompatibleSourceAppException(
    val packageName: String,
    message: String,
) : IllegalStateException(message)

interface ClonePlatformGateway {
    fun listInstalledApps(): List<InstalledSourceApp>
    fun listPackageFingerprints(): List<InstalledPackageFingerprint> =
        listInstalledApps().map {
            InstalledPackageFingerprint(
                packageName = it.packageName,
                versionCode = it.versionCode,
                lastUpdateTimeMs = it.lastUpdateTimeMs,
            )
        }
    fun loadInstalledAppsByPackageNames(packageNames: Set<String>): List<InstalledSourceApp> {
        if (packageNames.isEmpty()) return emptyList()
        return listInstalledApps().filter { it.packageName in packageNames }
    }
    fun isPackageInstalled(packageName: String): Boolean =
        listInstalledApps().any { it.packageName == packageName }
    fun requestInstallApk(apkFile: File, clonePackageName: String): Boolean
    fun requestInstallApkOutcome(apkFile: File, clonePackageName: String): InstallOutcome =
        if (requestInstallApk(apkFile, clonePackageName)) {
            InstallOutcome(succeeded = true, mode = InstallMode.SYSTEM_INSTALLER)
        } else {
            InstallOutcome(
                succeeded = false,
                mode = InstallMode.SYSTEM_INSTALLER,
                message = "系统安装器未完成安装或缺少未知应用安装权限",
            )
        }
    fun loadAppIconPng(packageName: String): ByteArray? = null
    fun canRequestSystemInstalls(): Boolean = true
    fun openInstallPermissionSettings() = Unit
    fun requestUninstallPackage(packageName: String): Boolean = false
    fun requestUninstallPackageOutcome(packageName: String): InstallOutcome =
        if (requestUninstallPackage(packageName)) {
            InstallOutcome(succeeded = true, mode = InstallMode.SYSTEM_INSTALLER)
        } else {
            InstallOutcome(
                succeeded = false,
                mode = InstallMode.SYSTEM_INSTALLER,
                message = "系统卸载器未完成卸载或用户取消操作",
            )
        }
    fun launchPackage(packageName: String): Boolean = false
    fun openKeepAliveSettings(packageName: String): Boolean = false
    fun readCloneCrashSummary(clonePackageName: String): CloneCrashLogPayload? = null
}

interface PrivilegedApkInstaller {
    fun status(): ShizukuStatus
    fun installSilently(apkFile: File, clonePackageName: String): InstallOutcome
    fun uninstallSilently(packageName: String): InstallOutcome = InstallOutcome(
        succeeded = false,
        mode = InstallMode.SHIZUKU_SILENT,
        message = "当前安装器不支持 Shizuku 静默卸载",
        requiresFallback = true,
    )
    fun clearAppDataSilently(packageName: String): InstallOutcome = InstallOutcome(
        succeeded = false,
        mode = InstallMode.SHIZUKU_SILENT,
        message = "当前安装器不支持 Shizuku 静默清空应用数据",
        requiresFallback = true,
    )
}
