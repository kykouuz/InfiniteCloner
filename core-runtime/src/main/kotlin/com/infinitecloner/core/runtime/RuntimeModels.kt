package com.infinitecloner.core.runtime

import java.io.File

data class CloneSeed(
    val seedVersion: Int,
    val targetPackageName: String,
    val sourceDisplayName: String,
    val clonePackageName: String,
    val cloneDisplayName: String,
    val slotNumber: Int,
    val sourceVersionCode: Long,
    val createdAtEpochMs: Long,
)

data class SourceAppRuntimeInfo(
    val packageName: String,
    val versionCode: Long,
    val baseApkPath: String,
    val splitApkPaths: List<String> = emptyList(),
    val nativeLibraryDir: String? = null,
    val applicationClassName: String? = null,
    val appComponentFactory: String? = null,
    val launcherActivityName: String? = null,
    val applicationThemeResId: Int = 0,
)

sealed class BootstrapDecision {
    data class LaunchSourceApp(
        val seed: CloneSeed,
        val sourceInfo: SourceAppRuntimeInfo,
    ) : BootstrapDecision()

    data class ShowRecoveryGuide(
        val targetPackageName: String,
        val sourceDisplayName: String,
        val cloneDisplayName: String,
        val slotNumber: Int,
        val title: String,
        val message: String,
    ) : BootstrapDecision()

    data class ShowStartupError(
        val title: String,
        val sanitizedSummary: String,
        val crashLogFile: File?,
    ) : BootstrapDecision()
}

data class CloneStoragePolicyContext(
    val sourcePackageName: String,
    val clonePackageName: String,
    val userId: Int = 0,
)

enum class PathAccessMode {
    ISOLATED_REDIRECT,
    READ_ONLY_PASSTHROUGH,
    SHARED_PASSTHROUGH,
    ALREADY_ISOLATED,
}

data class PathResolution(
    val originalPath: String,
    val resolvedPath: String,
    val mode: PathAccessMode,
) {
    val wasRedirected: Boolean
        get() = mode == PathAccessMode.ISOLATED_REDIRECT
}

data class NativePathRedirectRule(
    val sourcePrefix: String,
    val targetPrefix: String,
)

data class CloneIdentityContext(
    val sourcePackageName: String,
    val clonePackageName: String,
    val cloneUid: Int,
)

sealed class PackageQueryResolution {
    data class SpoofAsSource(
        val queryTargetPackage: String,
        val visiblePackageName: String,
        val spoofSignaturesAndSigningInfo: Boolean,
        val preserveIsolatedDataDirs: Boolean,
    ) : PackageQueryResolution()

    data object PassThrough : PackageQueryResolution()
}

data class AttributionSourceEntry(
    val uid: Int,
    val packageName: String?,
    val attributionTag: String? = null,
)
