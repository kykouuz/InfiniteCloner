package com.infinitecloner.core.clone

import com.android.apksig.ApkSigner
import com.android.apksig.KeyConfig
import java.io.File
import java.io.FilterOutputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

internal object CloneApkBuilder {
    private const val MANIFEST_ENTRY = "AndroidManifest.xml"
    private const val RESOURCES_ARSC_ENTRY = "resources.arsc"
    private const val CLONE_SEED_ASSET_ENTRY = "assets/ic_clone_seed.json"
    private const val MIN_SDK_VERSION = 28

    fun buildSignedCloneApk(
        stubTemplateApk: File,
        outputSignedApk: File,
        manifestRewriteRequest: ManifestRewriteRequest,
        seedJsonPayload: String,
        signingMaterial: SigningMaterial,
        launcherIconPng: ByteArray? = null,
    ) {
        require(stubTemplateApk.isFile) { "Stub template APK not found: ${stubTemplateApk.absolutePath}" }
        outputSignedApk.parentFile?.mkdirs()

        val unsignedApk = File(outputSignedApk.parentFile, "${outputSignedApk.nameWithoutExtension}.unsigned.apk")
        try {
            repackageAndAlign(
                stubTemplateApk = stubTemplateApk,
                unsignedApk = unsignedApk,
                manifestRewriteRequest = manifestRewriteRequest,
                seedJsonBytes = seedJsonPayload.toByteArray(Charsets.UTF_8),
                launcherIconPng = launcherIconPng,
            )
            signApk(unsignedApk, outputSignedApk, signingMaterial)
        } finally {
            unsignedApk.delete()
        }
    }

    private fun repackageAndAlign(
        stubTemplateApk: File,
        unsignedApk: File,
        manifestRewriteRequest: ManifestRewriteRequest,
        seedJsonBytes: ByteArray,
        launcherIconPng: ByteArray?,
    ) {
        ZipFile(stubTemplateApk).use { inputZip ->
            val allEntries = inputZip.entries().toList()
            val iconEntryNames = if (launcherIconPng != null) {
                resolveLauncherIconEntries(allEntries.map { it.name })
            } else {
                emptySet()
            }

            val countingOut = CountingOutputStream(unsignedApk.outputStream().buffered())
            ZipOutputStream(countingOut).use { zos ->
                for (entry in allEntries) {
                    val name = entry.name
                    if (entry.isDirectory || isSignatureMetadataEntry(name) || name == CLONE_SEED_ASSET_ENTRY) {
                        continue
                    }

                    val payload = when {
                        name == MANIFEST_ENTRY -> {
                            val rawBytes = inputZip.getInputStream(entry).use { it.readBytes() }
                            AxmlManifestRewriter.rewrite(rawBytes, manifestRewriteRequest)
                        }
                        launcherIconPng != null && name in iconEntryNames -> launcherIconPng
                        else -> inputZip.getInputStream(entry).use { it.readBytes() }
                    }

                    val alignment = requiredAlignmentForEntry(name, entry.method)
                    if (alignment > 0) {
                        writeAlignedStoredEntry(zos, countingOut, name, payload, alignment)
                    } else {
                        writeDeflatedEntry(zos, name, payload)
                    }
                }

                // Inject autonomous clone seed config into assets/
                writeDeflatedEntry(zos, CLONE_SEED_ASSET_ENTRY, seedJsonBytes)
            }
        }
    }

    private fun resolveLauncherIconEntries(entryNames: List<String>): Set<String> {
        val resPngs = entryNames.filter { it.startsWith("res/") && it.endsWith(".png", ignoreCase = true) }
        val explicitIcons = resPngs.filter { it.contains("ic_launcher", ignoreCase = true) }
        if (explicitIcons.isNotEmpty()) return explicitIcons.toSet()
        // AGP optimizeReleaseResources shortens stub-template's single ic_launcher.png (e.g. res/Ko.png)
        return if (resPngs.size == 1) setOf(resPngs.single()) else emptySet()
    }

    private fun signApk(
        unsignedApk: File,
        outputSignedApk: File,
        signingMaterial: SigningMaterial,
    ) {
        val signerConfig = ApkSigner.SignerConfig.Builder(
            "infinitecloner",
            KeyConfig.Jca(signingMaterial.privateKey),
            listOf(signingMaterial.certificate),
        ).build()

        ApkSigner.Builder(listOf(signerConfig))
            .setInputApk(unsignedApk)
            .setOutputApk(outputSignedApk)
            .setV1SigningEnabled(true)
            .setV2SigningEnabled(true)
            .setV3SigningEnabled(true)
            .setMinSdkVersion(MIN_SDK_VERSION)
            .build()
            .sign()
    }

    private fun requiredAlignmentForEntry(name: String, originalMethod: Int): Int {
        return when {
            name == RESOURCES_ARSC_ENTRY -> 4
            name.endsWith(".so") -> 16384
            name.endsWith(".png", ignoreCase = true) -> 4
            originalMethod == ZipEntry.STORED -> 4
            else -> 0
        }
    }

    private fun writeAlignedStoredEntry(
        zos: ZipOutputStream,
        countingOut: CountingOutputStream,
        name: String,
        payload: ByteArray,
        alignment: Int,
    ) {
        zos.flush()
        val headerPos = countingOut.bytesWritten
        val nameBytesLength = name.toByteArray(Charsets.UTF_8).size
        val rawDataOffset = headerPos + 30L + nameBytesLength
        val padding = ((alignment - (rawDataOffset % alignment)) % alignment).toInt()

        val entry = ZipEntry(name).apply {
            method = ZipEntry.STORED
            size = payload.size.toLong()
            compressedSize = payload.size.toLong()
            crc = CRC32().apply { update(payload) }.value
            time = 0L
            if (padding > 0) {
                extra = ByteArray(padding)
            }
        }
        zos.putNextEntry(entry)
        zos.write(payload)
        zos.closeEntry()
        zos.flush()
    }

    private fun writeDeflatedEntry(
        zos: ZipOutputStream,
        name: String,
        payload: ByteArray,
    ) {
        val entry = ZipEntry(name).apply {
            method = ZipEntry.DEFLATED
            time = 0L
        }
        zos.putNextEntry(entry)
        zos.write(payload)
        zos.closeEntry()
        zos.flush()
    }

    private fun isSignatureMetadataEntry(name: String): Boolean {
        if (!name.startsWith("META-INF/")) return false
        val upper = name.uppercase()
        return upper == "META-INF/MANIFEST.MF" ||
            upper.endsWith(".SF") ||
            upper.endsWith(".RSA") ||
            upper.endsWith(".DSA") ||
            upper.endsWith(".EC")
    }

    private class CountingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        var bytesWritten: Long = 0L
            private set

        override fun write(b: Int) {
            out.write(b)
            bytesWritten++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            bytesWritten += len
        }
    }
}
