package com.infinitecloner.core.clone

import com.infinitecloner.core.runtime.VirtualDeviceProfile
import java.io.File

enum class AbiCompatibility {
    COMPATIBLE,
    INCOMPATIBLE_32BIT_ONLY,
}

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
)

data class BatchCloneResult(
    val sourcePackageName: String,
    val requestedCount: Int,
    val allocatedSlots: List<Int>,
    val items: List<BatchCloneItemResult>,
    val installModeUsed: InstallMode,
    val fellBackToSystemInstaller: Boolean = false,
) {
    val succeededCount: Int get() = items.count { it.installSucceeded }
    val failedCount: Int get() = items.size - succeededCount
}

class IncompatibleSourceAppException(
    val packageName: String,
    message: String,
) : IllegalStateException(message)

interface ClonePlatformGateway {
    fun listInstalledApps(): List<InstalledSourceApp>
    fun requestInstallApk(apkFile: File, clonePackageName: String): Boolean
    fun loadAppIconPng(packageName: String): ByteArray? = null
    fun canRequestSystemInstalls(): Boolean = true
    fun openInstallPermissionSettings() = Unit
}

interface PrivilegedApkInstaller {
    fun status(): ShizukuStatus
    fun installSilently(apkFile: File, clonePackageName: String): InstallOutcome
}
