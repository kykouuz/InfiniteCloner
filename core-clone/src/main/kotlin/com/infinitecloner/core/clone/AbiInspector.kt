package com.infinitecloner.core.clone

import java.io.File
import java.util.zip.ZipFile

internal object AbiInspector {
    private const val ARM64_ABI = "arm64-v8a"
    const val REASON_32BIT_ONLY =
        "仅含 32 位原生库（缺失 arm64-v8a），纯 64 位设备不支持创建分身实例"

    fun inspect(apkFiles: List<File>): Pair<AbiCompatibility, String?> {
        val discoveredAbis = linkedSetOf<String>()
        for (apkFile in apkFiles) {
            if (!apkFile.isFile) continue
            ZipFile(apkFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val name = entries.nextElement().name
                    if (name.startsWith("lib/") && name.endsWith(".so")) {
                        val segments = name.split('/')
                        if (segments.size >= 3 && segments[1].isNotEmpty()) {
                            discoveredAbis += segments[1]
                        }
                    }
                }
            }
        }
        return if (discoveredAbis.isNotEmpty() && ARM64_ABI !in discoveredAbis) {
            AbiCompatibility.INCOMPATIBLE_32BIT_ONLY to REASON_32BIT_ONLY
        } else {
            AbiCompatibility.COMPATIBLE to null
        }
    }
}
