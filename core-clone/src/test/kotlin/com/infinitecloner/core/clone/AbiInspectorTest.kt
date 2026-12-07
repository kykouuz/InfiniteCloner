package com.infinitecloner.core.clone

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class AbiInspectorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun exitsEarlyOnceArm64NativeLibIsEncounteredAcrossEntriesAndSplitApks() {
        val tailEntries = (0 until 2_000).map { index -> "assets/blob_$index.bin" }
        val baseApk = createZipApk(
            name = "large_base.apk",
            entries = listOf(
                "classes.dex",
                "lib/armeabi-v7a/libpre.so",
                "lib/arm64-v8a/libmain.so",
            ) + tailEntries,
        )
        val trailingSplitApk = createZipApk(
            name = "split_xxhdpi.apk",
            entries = listOf("resources.arsc", "res/drawable/bg.png"),
        )

        val openedFiles = mutableListOf<File>()
        var scannedEntryCount = 0
        val inspector = AbiInspector(
            scanZipEntries = { file, visitor ->
                openedFiles += file
                AbiInspector.defaultScanZipEntries(file) { entryName ->
                    scannedEntryCount++
                    visitor(entryName)
                }
            },
        )

        val (compatibility, reason) = inspector.inspect(listOf(baseApk, trailingSplitApk))

        assertEquals(AbiCompatibility.COMPATIBLE, compatibility)
        assertEquals(null, reason)
        assertEquals(listOf(baseApk), openedFiles)
        assertEquals(3, scannedEntryCount)
    }

    @Test
    fun cachesInspectionResultsByPathSizeAndModifiedTimeAcrossRepeatedScans() {
        val pureJavaApk = createZipApk("pure.apk", entries = listOf("classes.dex", "resources.arsc"))
        val arm32OnlyApk = createZipApk("arm32.apk", entries = listOf("classes.dex", "lib/armeabi-v7a/l.so"))
        val arm64SplitApk = createZipApk("split_arm64.apk", entries = listOf("lib/arm64-v8a/libcore.so"))
        val openCounts = linkedMapOf<String, Int>()

        val inspector = AbiInspector(
            scanZipEntries = { file, visitor ->
                openCounts[file.name] = (openCounts[file.name] ?: 0) + 1
                AbiInspector.defaultScanZipEntries(file, visitor)
            },
        )

        // First scan populates cache for pure.apk (NO_NATIVE_LIBS) and arm32.apk (NON_ARM64_ONLY)
        val firstIncompatible = inspector.inspect(listOf(pureJavaApk, arm32OnlyApk))
        assertEquals(AbiCompatibility.INCOMPATIBLE_32BIT_ONLY, firstIncompatible.first)
        assertEquals(1, openCounts["pure.apk"])
        assertEquals(1, openCounts["arm32.apk"])

        // Repeated scan in the same session hits cache without reopening ZIPs
        val cachedIncompatible = inspector.inspect(listOf(pureJavaApk, arm32OnlyApk))
        assertEquals(AbiCompatibility.INCOMPATIBLE_32BIT_ONLY, cachedIncompatible.first)
        assertEquals(1, openCounts["pure.apk"])
        assertEquals(1, openCounts["arm32.apk"])

        // Compatible split APK scan caches and avoids reopening on repeat
        assertEquals(AbiCompatibility.COMPATIBLE, inspector.inspect(listOf(pureJavaApk, arm64SplitApk)).first)
        assertEquals(1, openCounts["pure.apk"])
        assertEquals(1, openCounts["split_arm64.apk"])
        assertEquals(AbiCompatibility.COMPATIBLE, inspector.inspect(listOf(pureJavaApk, arm64SplitApk)).first)
        assertEquals(1, openCounts["split_arm64.apk"])

        // Overwriting APK with same path and byte size but newer lastModified invalidates only that APK
        val prevLength = arm32OnlyApk.length()
        val prevModified = arm32OnlyApk.lastModified()
        writeZipEntriesToFile(arm32OnlyApk, listOf("classes.dex", "lib/arm64-v8a/lib.so"))
        assertEquals(prevLength, arm32OnlyApk.length())
        arm32OnlyApk.setLastModified(prevModified + 5_000L)

        val afterMtimeUpdate = inspector.inspect(listOf(pureJavaApk, arm32OnlyApk))
        assertEquals(AbiCompatibility.COMPATIBLE, afterMtimeUpdate.first)
        assertEquals(1, openCounts["pure.apk"])
        assertEquals(2, openCounts["arm32.apk"])

        // Overwriting APK with same path and identical lastModified but different byte size invalidates cache too
        val mtimeBeforeSizeUpdate = arm32OnlyApk.lastModified()
        writeZipEntriesToFile(arm32OnlyApk, listOf("classes.dex", "lib/armeabi-v7a/l.so", "assets/extra.bin"))
        arm32OnlyApk.setLastModified(mtimeBeforeSizeUpdate)

        val afterSizeUpdate = inspector.inspect(listOf(pureJavaApk, arm32OnlyApk))
        assertEquals(AbiCompatibility.INCOMPATIBLE_32BIT_ONLY, afterSizeUpdate.first)
        assertEquals(1, openCounts["pure.apk"])
        assertEquals(3, openCounts["arm32.apk"])
    }

    @Test
    fun evictsLeastRecentlyUsedEntriesWhenMaxCacheEntriesIsExceeded() {
        val apkA = createZipApk("a.apk", entries = listOf("lib/armeabi-v7a/a.so"))
        val apkB = createZipApk("b.apk", entries = listOf("lib/armeabi-v7a/b.so"))
        val apkC = createZipApk("c.apk", entries = listOf("lib/armeabi-v7a/c.so"))
        val openCounts = linkedMapOf<String, Int>()

        val inspector = AbiInspector(
            maxCacheEntries = 2,
            scanZipEntries = { file, visitor ->
                openCounts[file.name] = (openCounts[file.name] ?: 0) + 1
                AbiInspector.defaultScanZipEntries(file, visitor)
            },
        )

        inspector.inspect(listOf(apkA))
        inspector.inspect(listOf(apkB))
        // Access A again so B becomes least recently used
        inspector.inspect(listOf(apkA))
        assertEquals(1, openCounts["a.apk"])
        // Inserting C must evict B while retaining A and C
        inspector.inspect(listOf(apkC))

        inspector.inspect(listOf(apkA))
        assertEquals(1, openCounts["a.apk"])
        inspector.inspect(listOf(apkB))
        assertEquals(2, openCounts["b.apk"])
    }

    private fun createZipApk(name: String, entries: List<String>): File {
        val file = tempFolder.newFile(name)
        writeZipEntriesToFile(file, entries)
        return file
    }

    private fun writeZipEntriesToFile(file: File, entries: List<String>) {
        ZipOutputStream(file.outputStream()).use { zos ->
            for (entry in entries) {
                zos.putNextEntry(ZipEntry(entry))
                zos.write(byteArrayOf(0x01, 0x02))
                zos.closeEntry()
            }
        }
    }
}
