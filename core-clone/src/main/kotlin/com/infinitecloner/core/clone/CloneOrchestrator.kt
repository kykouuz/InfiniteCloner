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
    private val privilegedInstaller: PrivilegedApkInstaller? = null,
) {
    private val signingKeyStore = DeviceSigningKeyStore(File(storageDir, "signing"))

    fun signingCertificateSha256(): String = signingKeyStore.getOrCreate().sha256Fingerprint

    fun currentShizukuStatus(): ShizukuStatus =
        privilegedInstaller?.status() ?: ShizukuStatus.NOT_INSTALLED

    fun currentInstallMode(): InstallMode =
        if (currentShizukuStatus() == ShizukuStatus.READY) {
            InstallMode.SHIZUKU_SILENT
        } else {
            InstallMode.SYSTEM_INSTALLER
        }

    fun listSourceApps(query: String = ""): List<SourceAppCatalogItem> {
        val allInstalled = platformGateway.listInstalledApps()
        val installedPackageNames = allInstalled.map { it.packageName }
        val normalizedQuery = query.trim().lowercase()

        return allInstalled
            .filterNot { it.isSystemApp }
            .filterNot { isInfiniteClonerPackage(it.packageName) }
            .filter { app ->
                normalizedQuery.isEmpty() ||
                    app.displayName.lowercase().contains(normalizedQuery) ||
                    app.packageName.lowercase().contains(normalizedQuery)
            }
            .map { app ->
                val allApks = app.allApkFiles()
                val (compatibility, reason) = AbiInspector.inspect(allApks)
                val occupiedSlots = findOccupiedSlotsInPackages(app.packageName, installedPackageNames)
                SourceAppCatalogItem(
                    packageName = app.packageName,
                    displayName = app.displayName,
                    versionName = app.versionName,
                    versionCode = app.versionCode,
                    abiCompatibility = compatibility,
                    incompatibilityReason = reason,
                    splitApkCount = (allApks.size - 1).coerceAtLeast(0),
                    installedCloneCount = occupiedSlots.size,
                )
            }
            .sortedBy { it.displayName.lowercase() }
    }

    fun findOccupiedSlots(sourcePackageName: String): Set<Int> {
        val installedPackageNames = platformGateway.listInstalledApps().map { it.packageName }
        return findOccupiedSlotsInPackages(sourcePackageName, installedPackageNames)
    }

    fun allocateNextSlots(sourcePackageName: String, count: Int): List<Int> {
        require(count >= 1) { "创建数量必须为正整数，当前为 $count" }
        val occupied = findOccupiedSlots(sourcePackageName)
        return allocateSlotsSkipping(occupied, count)
    }

    fun createClone(
        sourcePackageName: String,
        slotNumber: Int = 1,
        remark: String? = null,
    ): CloneCreationResult {
        require(slotNumber >= 1) { "分身槽位必须大于等于 1，当前为 $slotNumber" }
        val sourceApp = resolveCompatibleSourceApp(sourcePackageName, platformGateway.listInstalledApps())
        val sourceIconPng = platformGateway.loadAppIconPng(sourceApp.packageName)
        val normalizedRemark = remark?.trim()?.takeIf { it.isNotEmpty() }
        val cloneDisplayName = formatCloneDisplayName(
            sourceDisplayName = sourceApp.displayName,
            slotNumber = slotNumber,
            batchCount = 1,
            sharedRemark = normalizedRemark,
        )
        val artifact = buildSignedCloneArtifact(
            sourceApp = sourceApp,
            slotNumber = slotNumber,
            cloneDisplayName = cloneDisplayName,
            customRemark = normalizedRemark,
            sourceIconPng = sourceIconPng,
        )
        val outcome = dispatchInstall(artifact.apkFile, artifact.clonePackageName)
        return CloneCreationResult(
            sourcePackageName = sourceApp.packageName,
            clonePackageName = artifact.clonePackageName,
            slotNumber = slotNumber,
            displayName = cloneDisplayName,
            apkFile = artifact.apkFile,
            signingCertificateSha256 = artifact.signingCertificateSha256,
            installDispatched = outcome.succeeded,
            virtualDeviceProfile = artifact.virtualDeviceProfile,
            remark = normalizedRemark,
            installMode = outcome.mode,
        )
    }

    fun createClonesBatch(
        request: BatchCloneRequest,
        onProgress: (BatchCloneProgress) -> Unit = {},
    ): BatchCloneResult {
        require(request.count >= 1) { "创建数量必须为正整数，当前为 ${request.count}" }
        val installedApps = platformGateway.listInstalledApps()
        val sourceApp = resolveCompatibleSourceApp(request.sourcePackageName, installedApps)
        val occupiedSlots = findOccupiedSlotsInPackages(
            sourcePackageName = sourceApp.packageName,
            installedPackageNames = installedApps.map { it.packageName },
        )
        val allocatedSlots = allocateSlotsSkipping(occupiedSlots, request.count)
        val initialMode = currentInstallMode()

        // Fail fast once if system-installer fallback lacks unknown-sources permission (avoid N Settings launches)
        if (initialMode == InstallMode.SYSTEM_INSTALLER && !platformGateway.canRequestSystemInstalls()) {
            platformGateway.openInstallPermissionSettings()
            val sharedRemark = request.remark?.trim()?.takeIf { it.isNotEmpty() }
            val failedItems = allocatedSlots.map { slot ->
                val displayName = formatCloneDisplayName(
                    sourceDisplayName = sourceApp.displayName,
                    slotNumber = slot,
                    batchCount = request.count,
                    sharedRemark = sharedRemark,
                )
                BatchCloneItemResult(
                    slotNumber = slot,
                    clonePackageName = buildClonePackageName(sourceApp.packageName, slot),
                    displayName = displayName,
                    remark = sharedRemark,
                    result = null,
                    installMode = InstallMode.SYSTEM_INSTALLER,
                    installSucceeded = false,
                    errorMessage = "请先授予「安装未知应用」权限后再批量创建分身",
                )
            }
            return BatchCloneResult(
                sourcePackageName = sourceApp.packageName,
                requestedCount = request.count,
                allocatedSlots = allocatedSlots,
                items = failedItems,
                installModeUsed = InstallMode.SYSTEM_INSTALLER,
                fellBackToSystemInstaller = false,
            )
        }

        val sourceIconPng = platformGateway.loadAppIconPng(sourceApp.packageName)
        val sharedRemark = request.remark?.trim()?.takeIf { it.isNotEmpty() }
        val items = ArrayList<BatchCloneItemResult>(allocatedSlots.size)

        for ((index, slotNumber) in allocatedSlots.withIndex()) {
            val oneBasedIndex = index + 1
            val cloneDisplayName = formatCloneDisplayName(
                sourceDisplayName = sourceApp.displayName,
                slotNumber = slotNumber,
                batchCount = request.count,
                sharedRemark = sharedRemark,
            )
            val clonePackageName = buildClonePackageName(sourceApp.packageName, slotNumber)
            val plannedMode = currentInstallMode()

            onProgress(
                BatchCloneProgress(
                    currentIndex = oneBasedIndex,
                    totalCount = request.count,
                    slotNumber = slotNumber,
                    cloneDisplayName = cloneDisplayName,
                    stage = BatchCloneStage.BUILDING_APK,
                    installMode = plannedMode,
                    message = "[$oneBasedIndex/${request.count}] 正在为「$cloneDisplayName」构建分身槽位 #$slotNumber 安装包…",
                ),
            )

            val buildResult = runCatching {
                buildSignedCloneArtifact(
                    sourceApp = sourceApp,
                    slotNumber = slotNumber,
                    cloneDisplayName = cloneDisplayName,
                    customRemark = sharedRemark,
                    sourceIconPng = sourceIconPng,
                )
            }

            if (buildResult.isFailure) {
                val errMsg = buildResult.exceptionOrNull()?.message ?: "构建分身 APK 失败"
                items += BatchCloneItemResult(
                    slotNumber = slotNumber,
                    clonePackageName = clonePackageName,
                    displayName = cloneDisplayName,
                    remark = sharedRemark,
                    result = null,
                    installMode = plannedMode,
                    installSucceeded = false,
                    errorMessage = errMsg,
                )
                onProgress(
                    BatchCloneProgress(
                        currentIndex = oneBasedIndex,
                        totalCount = request.count,
                        slotNumber = slotNumber,
                        cloneDisplayName = cloneDisplayName,
                        stage = BatchCloneStage.FAILED_ITEM,
                        installMode = plannedMode,
                        message = "[$oneBasedIndex/${request.count}] 「$cloneDisplayName」构建失败：$errMsg",
                    ),
                )
                continue
            }

            val artifact = buildResult.getOrThrow()
            val installActionLabel = if (plannedMode == InstallMode.SHIZUKU_SILENT) {
                "正在通过 Shizuku 静默安装"
            } else {
                "正在调起系统安装器安装"
            }
            onProgress(
                BatchCloneProgress(
                    currentIndex = oneBasedIndex,
                    totalCount = request.count,
                    slotNumber = slotNumber,
                    cloneDisplayName = cloneDisplayName,
                    stage = BatchCloneStage.INSTALLING,
                    installMode = plannedMode,
                    message = "[$oneBasedIndex/${request.count}] $installActionLabel「$cloneDisplayName」…",
                ),
            )

            val outcome = dispatchInstall(artifact.apkFile, artifact.clonePackageName)
            val creationResult = CloneCreationResult(
                sourcePackageName = sourceApp.packageName,
                clonePackageName = artifact.clonePackageName,
                slotNumber = slotNumber,
                displayName = cloneDisplayName,
                apkFile = artifact.apkFile,
                signingCertificateSha256 = artifact.signingCertificateSha256,
                installDispatched = outcome.succeeded,
                virtualDeviceProfile = artifact.virtualDeviceProfile,
                remark = sharedRemark,
                installMode = outcome.mode,
            )

            items += BatchCloneItemResult(
                slotNumber = slotNumber,
                clonePackageName = artifact.clonePackageName,
                displayName = cloneDisplayName,
                remark = sharedRemark,
                result = creationResult,
                installMode = outcome.mode,
                installSucceeded = outcome.succeeded,
                errorMessage = if (outcome.succeeded) null else outcome.message,
            )

            onProgress(
                BatchCloneProgress(
                    currentIndex = oneBasedIndex,
                    totalCount = request.count,
                    slotNumber = slotNumber,
                    cloneDisplayName = cloneDisplayName,
                    stage = if (outcome.succeeded) BatchCloneStage.COMPLETED_ITEM else BatchCloneStage.FAILED_ITEM,
                    installMode = outcome.mode,
                    message = if (outcome.succeeded) {
                        "[$oneBasedIndex/${request.count}] 已完成「$cloneDisplayName」（槽位 #$slotNumber）"
                    } else {
                        "[$oneBasedIndex/${request.count}] 「$cloneDisplayName」安装未完成：${outcome.message ?: "请检查安装权限"}"
                    },
                ),
            )
        }

        val usedSystemInstaller = items.any { it.installMode == InstallMode.SYSTEM_INSTALLER }
        val usedShizukuSilent = items.any { it.installMode == InstallMode.SHIZUKU_SILENT }
        val resolvedBatchMode = when {
            usedSystemInstaller -> InstallMode.SYSTEM_INSTALLER
            usedShizukuSilent -> InstallMode.SHIZUKU_SILENT
            else -> initialMode
        }
        val fellBackMidQueue = initialMode == InstallMode.SHIZUKU_SILENT && usedSystemInstaller

        return BatchCloneResult(
            sourcePackageName = sourceApp.packageName,
            requestedCount = request.count,
            allocatedSlots = allocatedSlots,
            items = items,
            installModeUsed = resolvedBatchMode,
            fellBackToSystemInstaller = fellBackMidQueue,
        )
    }

    private fun resolveCompatibleSourceApp(
        sourcePackageName: String,
        installedApps: List<InstalledSourceApp>,
    ): InstalledSourceApp {
        val sourceApp = installedApps
            .firstOrNull { !it.isSystemApp && it.packageName == sourcePackageName }
            ?: throw IllegalArgumentException("未找到已安装的源应用：$sourcePackageName")

        val (compatibility, reason) = AbiInspector.inspect(sourceApp.allApkFiles())
        if (compatibility == AbiCompatibility.INCOMPATIBLE_32BIT_ONLY) {
            throw IncompatibleSourceAppException(
                packageName = sourcePackageName,
                message = reason ?: AbiInspector.REASON_32BIT_ONLY,
            )
        }
        return sourceApp
    }

    private fun buildSignedCloneArtifact(
        sourceApp: InstalledSourceApp,
        slotNumber: Int,
        cloneDisplayName: String,
        customRemark: String?,
        sourceIconPng: ByteArray?,
    ): BuiltCloneArtifact {
        val clonePackageName = buildClonePackageName(sourceApp.packageName, slotNumber)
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
                customRemark = customRemark,
            ),
        )

        val badgedIconPng = IconBadgeCompositor.composite(sourceIconPng, slotNumber)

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
            launcherIconPng = badgedIconPng,
        )

        return BuiltCloneArtifact(
            clonePackageName = clonePackageName,
            apkFile = outputApk,
            signingCertificateSha256 = signingMaterial.sha256Fingerprint,
            virtualDeviceProfile = virtualDeviceProfile,
        )
    }

    private fun dispatchInstall(apkFile: File, clonePackageName: String): InstallOutcome {
        val shizuku = privilegedInstaller
        if (shizuku != null && shizuku.status() == ShizukuStatus.READY) {
            val silentAttempt = runCatching {
                shizuku.installSilently(apkFile, clonePackageName)
            }
            val outcome = silentAttempt.getOrNull()
            if (outcome != null && !outcome.requiresFallback) {
                return outcome.copy(mode = InstallMode.SHIZUKU_SILENT)
            }
            // Shizuku dropped or lost authorization mid-queue -> smoothly fall back without error
        }

        val dispatched = platformGateway.requestInstallApk(apkFile, clonePackageName)
        return InstallOutcome(
            succeeded = dispatched,
            mode = InstallMode.SYSTEM_INSTALLER,
            message = if (dispatched) null else "系统安装器未完成安装或缺少未知应用安装权限",
        )
    }

    private data class BuiltCloneArtifact(
        val clonePackageName: String,
        val apkFile: File,
        val signingCertificateSha256: String,
        val virtualDeviceProfile: com.infinitecloner.core.runtime.VirtualDeviceProfile,
    )

    private fun findOccupiedSlotsInPackages(
        sourcePackageName: String,
        installedPackageNames: Collection<String>,
    ): Set<Int> {
        val prefix = "${buildClonePackagePrefix(sourcePackageName)}.s"
        val occupied = linkedSetOf<Int>()
        for (pkg in installedPackageNames) {
            if (pkg.startsWith(prefix)) {
                val suffix = pkg.removePrefix(prefix)
                val slot = suffix.toIntOrNull()
                if (slot != null && slot >= 1) {
                    occupied += slot
                }
            }
        }
        return occupied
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

        fun allocateSlotsSkipping(occupied: Set<Int>, count: Int): List<Int> {
            require(count >= 1) { "创建数量必须为正整数，当前为 $count" }
            val allocated = ArrayList<Int>(count)
            var candidate = 1
            while (allocated.size < count) {
                if (candidate !in occupied) {
                    allocated += candidate
                }
                candidate++
            }
            return allocated
        }

        fun formatCloneDisplayName(
            sourceDisplayName: String,
            slotNumber: Int,
            batchCount: Int = 1,
            sharedRemark: String? = null,
        ): String {
            val trimmedShared = sharedRemark?.trim()?.takeIf { it.isNotEmpty() }
            if (trimmedShared != null) {
                return if (batchCount <= 1) trimmedShared else "$trimmedShared #$slotNumber"
            }
            return "$sourceDisplayName #$slotNumber"
        }

        fun buildClonePackagePrefix(sourcePackageName: String): String {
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
            return "${CLONE_PACKAGE_PREFIX}${sanitized}_${shortHash}"
        }

        fun buildClonePackageName(sourcePackageName: String, slotNumber: Int): String =
            "${buildClonePackagePrefix(sourcePackageName)}.s$slotNumber"

        internal fun isInfiniteClonerPackage(packageName: String): Boolean {
            return packageName == MANAGER_PACKAGE_NAME ||
                packageName == STUB_TEMPLATE_PACKAGE ||
                packageName.startsWith(CLONE_PACKAGE_PREFIX)
        }
    }
}

