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
