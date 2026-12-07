package com.infinitecloner.core.clone

import java.io.File
import java.util.zip.ZipFile

internal class AbiInspector(
    private val maxCacheEntries: Int = DEFAULT_MAX_CACHE_ENTRIES,
    private val scanZipEntries: (File, (String) -> Boolean) -> Unit = ::defaultScanZipEntries,
) {
    init {
        require(maxCacheEntries >= 1) { "maxCacheEntries must be >= 1, got $maxCacheEntries" }
    }

    private enum class ApkAbiPresence {
        HAS_ARM64,
        HAS_NON_ARM64_ONLY,
        NO_NATIVE_LIBS,
    }

    private data class ApkCacheKey(
        val path: String,
        val sizeBytes: Long,
        val lastModifiedMs: Long,
    )

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<ApkCacheKey, ApkAbiPresence>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ApkCacheKey, ApkAbiPresence>?): Boolean {
            return size > maxCacheEntries
        }
    }

    fun inspect(apkFiles: List<File>): Pair<AbiCompatibility, String?> {
        var hasOtherNativeAbi = false
        for (apkFile in apkFiles) {
            if (!apkFile.isFile) continue
            val presence = inspectSingleApk(apkFile)
            when (presence) {
                ApkAbiPresence.HAS_ARM64 -> return AbiCompatibility.COMPATIBLE to null
                ApkAbiPresence.HAS_NON_ARM64_ONLY -> hasOtherNativeAbi = true
                ApkAbiPresence.NO_NATIVE_LIBS -> Unit
            }
        }
        return if (hasOtherNativeAbi) {
            AbiCompatibility.INCOMPATIBLE_32BIT_ONLY to REASON_32BIT_ONLY
        } else {
            AbiCompatibility.COMPATIBLE to null
        }
    }

    private fun inspectSingleApk(apkFile: File): ApkAbiPresence {
        val key = ApkCacheKey(
            path = apkFile.absolutePath,
            sizeBytes = apkFile.length(),
            lastModifiedMs = apkFile.lastModified(),
        )
        synchronized(cacheLock) {
            cache[key]?.let { return it }
        }

        var foundArm64 = false
        var foundOtherAbi = false
        scanZipEntries(apkFile) { name ->
            val abi = extractNativeLibAbi(name)
            when {
                abi == ARM64_ABI -> {
                    foundArm64 = true
                    false
                }
                abi != null -> {
                    foundOtherAbi = true
                    true
                }
                else -> true
            }
        }

        val presence = when {
            foundArm64 -> ApkAbiPresence.HAS_ARM64
            foundOtherAbi -> ApkAbiPresence.HAS_NON_ARM64_ONLY
            else -> ApkAbiPresence.NO_NATIVE_LIBS
        }
        synchronized(cacheLock) {
            cache[key] = presence
        }
        return presence
    }

    private fun extractNativeLibAbi(entryName: String): String? {
        if (!entryName.startsWith("lib/") || !entryName.endsWith(".so")) return null
        val secondSlash = entryName.indexOf('/', startIndex = 4)
        if (secondSlash <= 4) return null
        return entryName.substring(4, secondSlash)
    }

    companion object {
        private const val ARM64_ABI = "arm64-v8a"
        private const val DEFAULT_MAX_CACHE_ENTRIES = 512
        const val REASON_32BIT_ONLY =
            "仅含 32 位原生库（缺失 arm64-v8a），纯 64 位设备不支持创建分身实例"

        private val sharedInspector = AbiInspector()

        fun inspect(apkFiles: List<File>): Pair<AbiCompatibility, String?> =
            sharedInspector.inspect(apkFiles)

        fun defaultScanZipEntries(apkFile: File, visitor: (String) -> Boolean) {
            ZipFile(apkFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    if (!visitor(entries.nextElement().name)) {
                        break
                    }
                }
            }
        }
    }
}
