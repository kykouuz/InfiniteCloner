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
) {
    val isSplitApk: Boolean
        get() = splitApkCount > 0
}

data class CloneCreationResult(
    val sourcePackageName: String,
    val clonePackageName: String,
    val slotNumber: Int,
    val displayName: String,
    val apkFile: File,
    val signingCertificateSha256: String,
    val installDispatched: Boolean,
    val virtualDeviceProfile: VirtualDeviceProfile,
)

class IncompatibleSourceAppException(
    val packageName: String,
    message: String,
) : IllegalStateException(message)

interface ClonePlatformGateway {
    fun listInstalledApps(): List<InstalledSourceApp>
    fun requestInstallApk(apkFile: File, clonePackageName: String): Boolean
}
