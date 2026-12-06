package com.infinitecloner.core.clone

import com.infinitecloner.core.runtime.CloneSeed
import com.infinitecloner.core.runtime.CloneSeedCodec
import com.infinitecloner.core.runtime.StubRuntime
import java.io.File
import java.security.MessageDigest

class CloneOrchestrator(
    private val platformGateway: ClonePlatformGateway,
    private val storageDir: File,
    private val stubTemplateApkProvider: () -> File,
) {
    private val signingKeyStore = DeviceSigningKeyStore(File(storageDir, "signing"))

    fun signingCertificateSha256(): String = signingKeyStore.getOrCreate().sha256Fingerprint

    fun listSourceApps(): List<SourceAppCatalogItem> {
        return platformGateway.listInstalledApps()
            .filterNot { it.isSystemApp }
            .filterNot { isInfiniteClonerPackage(it.packageName) }
            .map { app ->
                val allApks = app.allApkFiles()
                val (compatibility, reason) = AbiInspector.inspect(allApks)
                SourceAppCatalogItem(
                    packageName = app.packageName,
                    displayName = app.displayName,
                    versionName = app.versionName,
                    versionCode = app.versionCode,
                    abiCompatibility = compatibility,
                    incompatibilityReason = reason,
                    splitApkCount = (allApks.size - 1).coerceAtLeast(0),
                )
            }
            .sortedBy { it.displayName.lowercase() }
    }

    fun createClone(sourcePackageName: String, slotNumber: Int = 1): CloneCreationResult {
        require(slotNumber >= 1) { "分身槽位必须大于等于 1，当前为 $slotNumber" }
        val sourceApp = platformGateway.listInstalledApps()
            .firstOrNull { !it.isSystemApp && it.packageName == sourcePackageName }
            ?: throw IllegalArgumentException("未找到已安装的源应用：$sourcePackageName")

        val (compatibility, reason) = AbiInspector.inspect(sourceApp.allApkFiles())
        if (compatibility == AbiCompatibility.INCOMPATIBLE_32BIT_ONLY) {
            throw IncompatibleSourceAppException(
                packageName = sourcePackageName,
                message = reason ?: AbiInspector.REASON_32BIT_ONLY,
            )
        }

        val clonePackageName = buildClonePackageName(sourceApp.packageName, slotNumber)
        val cloneDisplayName = "${sourceApp.displayName} #$slotNumber"
        val signingMaterial = signingKeyStore.getOrCreate()
        val outputDir = File(storageDir, "apks").apply { mkdirs() }
        val outputApk = File(outputDir, "$clonePackageName.apk")

        val safeForegroundServiceTypes = sourceApp.foregroundServiceTypes and FGS_TYPE_SPECIAL_USE.inv()
        val safeMirroredPermissions = buildMirroredPermissions(
            requestedPermissions = sourceApp.requestedPermissions,
            foregroundServiceTypes = safeForegroundServiceTypes,
        )
        val virtualDeviceProfile = StubRuntime.generateVirtualDeviceProfile()
        val seedJson = CloneSeedCodec.encode(
            CloneSeed(
                seedVersion = 1,
                targetPackageName = sourceApp.packageName,
                sourceDisplayName = sourceApp.displayName,
                clonePackageName = clonePackageName,
                cloneDisplayName = cloneDisplayName,
                slotNumber = slotNumber,
                sourceVersionCode = sourceApp.versionCode,
                createdAtEpochMs = System.currentTimeMillis(),
                virtualDeviceProfile = virtualDeviceProfile,
            ),
        )

        CloneApkBuilder.buildSignedCloneApk(
            stubTemplateApk = stubTemplateApkProvider(),
            outputSignedApk = outputApk,
            manifestRewriteRequest = ManifestRewriteRequest(
                newPackageName = clonePackageName,
                newApplicationLabel = cloneDisplayName,
                mirroredPermissions = safeMirroredPermissions,
                foregroundServiceTypes = safeForegroundServiceTypes,
            ),
            seedJsonPayload = seedJson,
            signingMaterial = signingMaterial,
        )

        val dispatched = platformGateway.requestInstallApk(outputApk, clonePackageName)
        return CloneCreationResult(
            sourcePackageName = sourceApp.packageName,
            clonePackageName = clonePackageName,
            slotNumber = slotNumber,
            displayName = cloneDisplayName,
            apkFile = outputApk,
            signingCertificateSha256 = signingMaterial.sha256Fingerprint,
            installDispatched = dispatched,
            virtualDeviceProfile = virtualDeviceProfile,
        )
    }

    private fun buildMirroredPermissions(
        requestedPermissions: List<String>,
        foregroundServiceTypes: Int,
    ): List<String> {
        val result = linkedSetOf<String>()
        for (raw in requestedPermissions) {
            val perm = raw.trim()
            if (perm.startsWith("android.permission.") ||
                perm.startsWith("com.android.launcher.permission.")
            ) {
                result += perm
            }
        }
        if (foregroundServiceTypes != 0) {
            result += "android.permission.FOREGROUND_SERVICE"
            for ((flag, permission) in FGS_TYPE_TO_PERMISSION) {
                if ((foregroundServiceTypes and flag) != 0) {
                    result += permission
                }
            }
        }
        return result.toList()
    }

    private fun InstalledSourceApp.allApkFiles(): List<File> =
        buildList {
            val seen = linkedSetOf<String>()
            if (seen.add(baseApkPath.path)) {
                add(baseApkPath)
            }
            for (split in splitApkPaths) {
                if (seen.add(split.path)) {
                    add(split)
                }
            }
        }

    companion object {
        const val MANAGER_PACKAGE_NAME = "com.infinitecloner.manager"
        const val CLONE_PACKAGE_PREFIX = "com.infinitecloner.clone."
        const val STUB_TEMPLATE_PACKAGE = "com.infinitecloner.stub.template"

        private const val FGS_TYPE_SPECIAL_USE = 0x40000000

        private val FGS_TYPE_TO_PERMISSION = listOf(
            0x00000001 to "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
            0x00000002 to "android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK",
            0x00000004 to "android.permission.FOREGROUND_SERVICE_PHONE_CALL",
            0x00000008 to "android.permission.FOREGROUND_SERVICE_LOCATION",
            0x00000010 to "android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE",
            0x00000020 to "android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION",
            0x00000040 to "android.permission.FOREGROUND_SERVICE_CAMERA",
            0x00000080 to "android.permission.FOREGROUND_SERVICE_MICROPHONE",
            0x00000100 to "android.permission.FOREGROUND_SERVICE_HEALTH",
            0x00000200 to "android.permission.FOREGROUND_SERVICE_REMOTE_MESSAGING",
            0x00000400 to "android.permission.FOREGROUND_SERVICE_SYSTEM_EXEMPTED",
            0x00002000 to "android.permission.FOREGROUND_SERVICE_MEDIA_PROCESSING",
        )

        fun buildClonePackageName(sourcePackageName: String, slotNumber: Int): String {
            val sanitized = sourcePackageName
                .lowercase()
                .replace(Regex("[^a-z0-9]+"), "_")
                .trim('_')
                .take(24)
                .ifEmpty { "app" }
                .let { if (it.first().isDigit()) "a_$it" else it }
            val shortHash = MessageDigest.getInstance("SHA-256")
                .digest(sourcePackageName.toByteArray(Charsets.UTF_8))
                .take(4)
                .joinToString("") { "%02x".format(it) }
            return "${CLONE_PACKAGE_PREFIX}${sanitized}_${shortHash}.s$slotNumber"
        }

        internal fun isInfiniteClonerPackage(packageName: String): Boolean {
            return packageName == MANAGER_PACKAGE_NAME ||
                packageName == STUB_TEMPLATE_PACKAGE ||
                packageName.startsWith(CLONE_PACKAGE_PREFIX)
        }
    }
}

