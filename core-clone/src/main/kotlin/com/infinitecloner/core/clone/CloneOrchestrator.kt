package com.infinitecloner.core.clone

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
                val (compatibility, reason) = AbiInspector.inspect(app.allApkFiles())
                SourceAppCatalogItem(
                    packageName = app.packageName,
                    displayName = app.displayName,
                    versionName = app.versionName,
                    versionCode = app.versionCode,
                    abiCompatibility = compatibility,
                    incompatibilityReason = reason,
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

        val safeMirroredPermissions = filterSafeMirrorPermissions(sourceApp.requestedPermissions)
        val seedJson = buildSeedJson(
            targetPackageName = sourceApp.packageName,
            sourceDisplayName = sourceApp.displayName,
            clonePackageName = clonePackageName,
            cloneDisplayName = cloneDisplayName,
            slotNumber = slotNumber,
            sourceVersionCode = sourceApp.versionCode,
        )

        CloneApkBuilder.buildSignedCloneApk(
            stubTemplateApk = stubTemplateApkProvider(),
            outputSignedApk = outputApk,
            manifestRewriteRequest = ManifestRewriteRequest(
                newPackageName = clonePackageName,
                newApplicationLabel = cloneDisplayName,
                mirroredPermissions = safeMirroredPermissions,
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
        )
    }

    private fun filterSafeMirrorPermissions(permissions: List<String>): List<String> {
        return permissions
            .map { it.trim() }
            .filter { perm ->
                perm.startsWith("android.permission.") ||
                    perm.startsWith("com.android.launcher.permission.")
            }
            .distinct()
    }

    private fun buildSeedJson(
        targetPackageName: String,
        sourceDisplayName: String,
        clonePackageName: String,
        cloneDisplayName: String,
        slotNumber: Int,
        sourceVersionCode: Long,
    ): String {
        val now = System.currentTimeMillis()
        return buildString {
            append('{')
            append("\"seedVersion\":1,")
            append("\"targetPackageName\":\"").append(escapeJson(targetPackageName)).append("\",")
            append("\"sourceDisplayName\":\"").append(escapeJson(sourceDisplayName)).append("\",")
            append("\"clonePackageName\":\"").append(escapeJson(clonePackageName)).append("\",")
            append("\"cloneDisplayName\":\"").append(escapeJson(cloneDisplayName)).append("\",")
            append("\"slotNumber\":").append(slotNumber).append(',')
            append("\"sourceVersionCode\":").append(sourceVersionCode).append(',')
            append("\"createdAtEpochMs\":").append(now)
            append('}')
        }
    }

    private fun escapeJson(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }

    private fun InstalledSourceApp.allApkFiles(): List<File> =
        buildList {
            add(baseApkPath)
            addAll(splitApkPaths)
        }

    companion object {
        const val MANAGER_PACKAGE_NAME = "com.infinitecloner.manager"
        const val CLONE_PACKAGE_PREFIX = "com.infinitecloner.clone."
        const val STUB_TEMPLATE_PACKAGE = "com.infinitecloner.stub.template"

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

