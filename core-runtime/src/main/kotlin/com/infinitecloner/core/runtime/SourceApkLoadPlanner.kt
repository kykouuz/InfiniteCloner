package com.infinitecloner.core.runtime

import java.io.File
import java.util.zip.ZipFile

internal object SourceApkLoadPlanner {
    private const val ARM64_LIB_PREFIX = "lib/arm64-v8a/"

    fun resolve(sourceInfo: SourceAppRuntimeInfo): SourceApkLoadPlan {
        val basePath = sourceInfo.baseApkPath.trim()
        val seen = linkedSetOf<String>()
        if (basePath.isNotEmpty()) {
            seen += basePath
        }
        val hasAlignedSplitNames = sourceInfo.splitNames.size == sourceInfo.splitApkPaths.size
        val normalizedSplits = mutableListOf<String>()
        val normalizedSplitNames = mutableListOf<String>()
        for (i in sourceInfo.splitApkPaths.indices) {
            val trimmed = sourceInfo.splitApkPaths[i].trim()
            if (trimmed.isNotEmpty() && seen.add(trimmed)) {
                normalizedSplits += trimmed
                if (hasAlignedSplitNames) {
                    normalizedSplitNames += sourceInfo.splitNames[i]
                }
            }
        }

        val allApks = buildList {
            if (basePath.isNotEmpty()) add(basePath)
            addAll(normalizedSplits)
        }

        val codeApks = mutableListOf<String>()
        if (basePath.isNotEmpty()) {
            codeApks += basePath
        }
        val nativeSearchPaths = mutableListOf<String>()
        sourceInfo.nativeLibraryDir?.trim()?.takeIf { it.isNotEmpty() }?.let {
            nativeSearchPaths += it
        }

        for (apkPath in allApks) {
            val inspection = inspectApkArchive(apkPath)
            if (apkPath != basePath && (inspection == null || inspection.hasDex)) {
                codeApks += apkPath
            }
            if (inspection == null || inspection.hasArm64Libs) {
                nativeSearchPaths += "$apkPath!/lib/arm64-v8a"
            }
        }

        return SourceApkLoadPlan(
            baseApkPath = basePath,
            splitApkPaths = normalizedSplits,
            splitNames = normalizedSplitNames,
            codeApkPaths = codeApks,
            resourceApkPaths = allApks,
            nativeLibrarySearchPaths = nativeSearchPaths,
        )
    }

    private data class ApkArchiveInspection(
        val hasDex: Boolean,
        val hasArm64Libs: Boolean,
    )

    private fun inspectApkArchive(apkPath: String): ApkArchiveInspection? {
        val file = File(apkPath)
        if (!file.isFile) return null
        return runCatching {
            ZipFile(file).use { zip ->
                var hasDex = false
                var hasArm64Libs = false
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val name = entries.nextElement().name
                    if (!hasDex && '/' !in name && name.endsWith(".dex")) {
                        hasDex = true
                    }
                    if (!hasArm64Libs && name.startsWith(ARM64_LIB_PREFIX) && name.endsWith(".so")) {
                        hasArm64Libs = true
                    }
                    if (hasDex && hasArm64Libs) break
                }
                ApkArchiveInspection(hasDex = hasDex, hasArm64Libs = hasArm64Libs)
            }
        }.getOrNull()
    }
}
