package com.infinitecloner.core.clone

import com.infinitecloner.core.runtime.CloneSeed
import com.infinitecloner.core.runtime.CloneSeedCodec
import com.infinitecloner.core.runtime.StubRuntime
import com.infinitecloner.core.runtime.VirtualDeviceProfile
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipFile

class CloneOrchestrator(
    private val platformGateway: ClonePlatformGateway,
    private val storageDir: File,
    private val stubTemplateApkProvider: () -> File,
    private val privilegedInstaller: PrivilegedApkInstaller? = null,
) {
    private val signingKeyStore = DeviceSigningKeyStore(File(storageDir, "signing"))

    fun signingCertificateSha256(): String = signingKeyStore.getOrCreate().sha256Fingerprint

    fun signingKeySummary(): SigningKeySummary = signingKeyStore.getSummary()

    fun exportSigningKeyBackup(passphrase: String): SigningKeyExportResult =
        signingKeyStore.exportEncryptedBackup(passphrase)

    fun importSigningKeyBackup(backupBytes: ByteArray, passphrase: String): SigningKeyImportResult {
        val result = signingKeyStore.importEncryptedBackup(backupBytes, passphrase)
        if (result.succeeded && result.keyChanged) {
            cleanupAllCachedCloneApks()
        }
        return result
    }

    fun inspectSigningKeyCompatibility(): SigningKeyCompatibilitySummary {
        val activeKey = signingKeySummary()
        val allInstalled = platformGateway.listInstalledApps()
        val installedClones = allInstalled.filter { it.packageName.startsWith(CLONE_PACKAGE_PREFIX) }
        var matchingCount = 0
        val mismatched = mutableListOf<String>()

        for (clone in installedClones) {
            val certFp = clone.signingCertificateSha256?.trim()?.lowercase()
            if (certFp != null) {
                if (certFp == activeKey.sha256Fingerprint.lowercase()) {
                    matchingCount++
                } else {
                    mismatched += clone.packageName
                }
            }
        }
        return SigningKeyCompatibilitySummary(
            activeKey = activeKey,
            totalInstalledClones = installedClones.size,
            matchingSignatureCloneCount = matchingCount,
            mismatchedSignatureClonePackages = mismatched.sorted(),
        )
    }

    fun collectDiagnosticsReport(
        environment: DiagnosticEnvironmentInfo,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): DiagnosticsReport {
        val keySummary = signingKeySummary()
        val shizukuStatus = currentShizukuStatus()
        val allInstalled = platformGateway.listInstalledApps()
        val sourceNamesByPkg = allInstalled
            .filterNot { it.isSystemApp }
            .filterNot { isInfiniteClonerPackage(it.packageName) }
            .associate { it.packageName to it.displayName }

        val cloneApps = allInstalled
            .filter { it.packageName.startsWith(CLONE_PACKAGE_PREFIX) }
            .sortedBy { it.packageName }

        val items = cloneApps.map { installedClone ->
            val seed = readCloneSeedFromApk(installedClone.baseApkPath)
            val sourcePkg = seed?.targetPackageName ?: "unknown"
            val sourceDisplay = sourceNamesByPkg[sourcePkg] ?: seed?.sourceDisplayName ?: sourcePkg
            val cloneDisplay = installedClone.displayName.takeIf {
                it.isNotBlank() && it != installedClone.packageName
            } ?: seed?.cloneDisplayName ?: installedClone.packageName
            val slot = seed?.slotNumber ?: parseSlotNumberFromPackageName(installedClone.packageName) ?: 0
            val certMatch = installedClone.signingCertificateSha256?.trim()?.lowercase()?.let {
                it == keySummary.sha256Fingerprint.lowercase()
            }
            val crashPayload = runCatching {
                platformGateway.readCloneCrashSummary(installedClone.packageName)
            }.getOrNull()
            val sanitizedCrash = crashPayload?.rawSummary
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { StubRuntime.sanitizeDiagnosticText(it).take(MAX_CLONE_CRASH_SUMMARY_CHARS) }

            CloneCrashDiagnosticItem(
                clonePackageName = installedClone.packageName,
                cloneDisplayName = cloneDisplay,
                sourcePackageName = sourcePkg,
                sourceDisplayName = sourceDisplay,
                slotNumber = slot,
                signatureMatchesManager = certMatch,
                sanitizedCrashSummary = sanitizedCrash,
                crashRecordedAtEpochMs = if (sanitizedCrash != null) crashPayload?.recordedAtEpochMs else null,
            )
        }.sortedWith(
            compareByDescending<CloneCrashDiagnosticItem> { it.sanitizedCrashSummary != null }
                .thenBy { it.sourceDisplayName.lowercase() }
                .thenBy { it.slotNumber },
        )

        val matchingCount = items.count { it.signatureMatchesManager == true }
        val mismatchedCount = items.count { it.signatureMatchesManager == false }
        val crashCount = items.count { it.sanitizedCrashSummary != null }

        val rawReportText = buildDiagnosticsReportText(
            generatedAtEpochMs = nowEpochMs,
            environment = environment,
            keySummary = keySummary,
            shizukuStatus = shizukuStatus,
            items = items,
            matchingCount = matchingCount,
            mismatchedCount = mismatchedCount,
            crashCount = crashCount,
        )
        val sanitizedReportText = StubRuntime.sanitizeDiagnosticText(rawReportText)

        return DiagnosticsReport(
            generatedAtEpochMs = nowEpochMs,
            environment = environment,
            signingKeySummary = keySummary,
            shizukuStatus = shizukuStatus,
            totalInstalledClones = items.size,
            matchingSignatureCloneCount = matchingCount,
            mismatchedSignatureCloneCount = mismatchedCount,
            cloneDiagnostics = items,
            crashCount = crashCount,
            copyableSanitizedText = sanitizedReportText,
        )
    }

    private fun buildDiagnosticsReportText(
        generatedAtEpochMs: Long,
        environment: DiagnosticEnvironmentInfo,
        keySummary: SigningKeySummary,
        shizukuStatus: ShizukuStatus,
        items: List<CloneCrashDiagnosticItem>,
        matchingCount: Int,
        mismatchedCount: Int,
        crashCount: Int,
    ): String {
        val utcFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return buildString {
            appendLine("=== InfiniteCloner 脱敏诊断摘要 ===")
            appendLine("generatedAtUtc=${utcFormat.format(Date(generatedAtEpochMs))}")
            appendLine("managerVersion=${environment.appVersionName} (${environment.appVersionCode})")
            appendLine("system=Android ${environment.androidRelease} (API ${environment.androidSdkInt})")
            appendLine("device=${environment.deviceManufacturer} ${environment.deviceModel}")
            appendLine("supportedAbis=${environment.supportedAbis.joinToString(",")}")
            appendLine("originOs=${environment.isOriginOsDevice}")
            appendLine("shizukuStatus=${shizukuStatus.name}")
            appendLine("signingKeyShort=${keySummary.shortFingerprint}")
            appendLine("signingKeySha256=${keySummary.formattedSha256Fingerprint}")
            appendLine(
                "installedClones=${items.size} (signatureMatched=$matchingCount, signatureMismatched=$mismatchedCount, crashRecords=$crashCount)",
            )
            appendLine()
            appendLine("--- 已装分身实例概览 ---")
            if (items.isEmpty()) {
                appendLine("(无已安装分身实例)")
            } else {
                for (item in items) {
                    val sigTag = when (item.signatureMatchesManager) {
                        true -> "签名一致"
                        false -> "签名不一致(需导入原签名密钥)"
                        null -> "签名未知"
                    }
                    val crashTag = if (item.sanitizedCrashSummary != null) "有崩溃摘要" else "无异常记录"
                    appendLine(
                        "- [${item.cloneDisplayName}] slot=#${item.slotNumber} pkg=${item.clonePackageName} " +
                            "source=${item.sourcePackageName} | $sigTag | $crashTag",
                    )
                }
            }
            appendLine()
            appendLine("--- 分身实例脱敏崩溃摘要 ---")
            val crashedItems = items.filter { it.sanitizedCrashSummary != null }
            if (crashedItems.isEmpty()) {
                appendLine("(未检测到分身实例启动或运行期崩溃日志)")
            } else {
                for (item in crashedItems) {
                    val timeLabel = item.crashRecordedAtEpochMs?.let { utcFormat.format(Date(it)) } ?: "unknown"
                    appendLine("[分身] ${item.cloneDisplayName} (${item.clonePackageName}) | source=${item.sourcePackageName} | recordedAtUtc=$timeLabel")
                    appendLine(item.sanitizedCrashSummary)
                    appendLine()
                }
            }
        }.trimEnd()
    }

    fun currentShizukuStatus(): ShizukuStatus =
        privilegedInstaller?.status() ?: ShizukuStatus.NOT_INSTALLED

    fun currentInstallMode(): InstallMode =
        if (currentShizukuStatus() == ShizukuStatus.READY) {
            InstallMode.SHIZUKU_SILENT
        } else {
            InstallMode.SYSTEM_INSTALLER
        }

    fun loadWorkspaceSnapshot(): ManagerWorkspaceSnapshot {
        val allInstalled = platformGateway.listInstalledApps()
        return ManagerWorkspaceSnapshot(
            signingCertificateSha256 = signingCertificateSha256(),
            cloneGroups = buildInstalledCloneGroups(allInstalled, query = ""),
            sourceApps = buildSourceAppsCatalog(allInstalled, query = ""),
        )
    }

    fun listSourceApps(query: String = ""): List<SourceAppCatalogItem> {
        return buildSourceAppsCatalog(platformGateway.listInstalledApps(), query)
    }

    private fun buildSourceAppsCatalog(
        allInstalled: List<InstalledSourceApp>,
        query: String,
    ): List<SourceAppCatalogItem> {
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

    fun listInstalledCloneGroups(query: String = ""): List<InstalledCloneGroup> {
        return buildInstalledCloneGroups(platformGateway.listInstalledApps(), query)
    }

    private fun buildInstalledCloneGroups(
        allInstalled: List<InstalledSourceApp>,
        query: String,
    ): List<InstalledCloneGroup> {
        val sourceAppsByPkg = allInstalled
            .filterNot { it.isSystemApp }
            .filterNot { isInfiniteClonerPackage(it.packageName) }
            .associateBy { it.packageName }

        val cloneInfos = allInstalled
            .filter { it.packageName.startsWith(CLONE_PACKAGE_PREFIX) }
            .mapNotNull { installedClone ->
                val seed = readCloneSeedFromApk(installedClone.baseApkPath) ?: return@mapNotNull null
                val sourceApp = sourceAppsByPkg[seed.targetPackageName]
                val (syncStatus, addedPerms, addedFgs) = evaluateVersionSync(installedClone, seed, sourceApp)
                val resolvedDisplayName = installedClone.displayName.takeIf {
                    it.isNotBlank() && it != installedClone.packageName
                } ?: seed.cloneDisplayName
                InstalledCloneInfo(
                    sourcePackageName = seed.targetPackageName,
                    sourceDisplayName = sourceApp?.displayName ?: seed.sourceDisplayName,
                    clonePackageName = installedClone.packageName,
                    displayName = resolvedDisplayName,
                    slotNumber = seed.slotNumber,
                    remark = seed.customRemark,
                    seedVersion = seed.seedVersion,
                    builtForSourceVersionCode = seed.sourceVersionCode,
                    currentSourceVersionCode = sourceApp?.versionCode,
                    currentSourceVersionName = sourceApp?.versionName,
                    virtualDeviceProfile = seed.virtualDeviceProfile,
                    profileDigest = formatVirtualDeviceProfileDigest(seed.virtualDeviceProfile),
                    syncStatus = syncStatus,
                    addedPermissions = addedPerms,
                    addedForegroundServiceTypes = addedFgs,
                )
            }

        val normalizedQuery = query.trim().lowercase()
        val grouped = cloneInfos
            .groupBy { it.sourcePackageName }
            .mapNotNull { (sourcePkg, items) ->
                val sortedClones = items.sortedBy { it.slotNumber }
                val sourceApp = sourceAppsByPkg[sourcePkg]
                val sourceDisplayName = sourceApp?.displayName ?: sortedClones.first().sourceDisplayName
                val matchesQuery = normalizedQuery.isEmpty() ||
                    sourceDisplayName.lowercase().contains(normalizedQuery) ||
                    sourcePkg.lowercase().contains(normalizedQuery) ||
                    sortedClones.any { clone ->
                        clone.displayName.lowercase().contains(normalizedQuery) ||
                            (clone.remark?.lowercase()?.contains(normalizedQuery) == true) ||
                            clone.clonePackageName.lowercase().contains(normalizedQuery)
                    }
                if (!matchesQuery) return@mapNotNull null

                val pendingUpgradeCount = sortedClones.count { it.syncStatus == CloneVersionSyncStatus.NEEDS_OVERLAY_UPGRADE }
                val hasVersionUpdate = sortedClones.any {
                    it.syncStatus == CloneVersionSyncStatus.NEEDS_OVERLAY_UPGRADE ||
                        it.syncStatus == CloneVersionSyncStatus.AUTO_HOT_SYNCED
                }
                InstalledCloneGroup(
                    sourcePackageName = sourcePkg,
                    sourceDisplayName = sourceDisplayName,
                    sourceVersionName = sourceApp?.versionName,
                    sourceVersionCode = sourceApp?.versionCode,
                    isSourceInstalled = sourceApp != null,
                    clones = sortedClones,
                    needsOverlayUpgrade = pendingUpgradeCount > 0,
                    hasVersionUpdate = hasVersionUpdate,
                    pendingUpgradeCount = pendingUpgradeCount,
                )
            }

        return grouped.sortedWith(
            compareByDescending<InstalledCloneGroup> { it.needsOverlayUpgrade }
                .thenBy { it.sourceDisplayName.lowercase() },
        )
    }

    fun launchClone(clonePackageName: String): Boolean {
        require(clonePackageName.startsWith(CLONE_PACKAGE_PREFIX)) {
            "仅支持启动由 InfiniteCloner 创建的分身实例：$clonePackageName"
        }
        return platformGateway.launchPackage(clonePackageName)
    }

    fun openCloneKeepAliveSettings(clonePackageName: String): Boolean {
        require(clonePackageName.startsWith(CLONE_PACKAGE_PREFIX)) {
            "仅支持为 InfiniteCloner 分身实例打开保活与权限设置：$clonePackageName"
        }
        return platformGateway.openKeepAliveSettings(clonePackageName)
    }

    fun updateCloneRemark(
        clonePackageName: String,
        newRemark: String?,
    ): CloneOperationResult {
        val allInstalled = platformGateway.listInstalledApps()
        val (_, existingSeed) = resolveInstalledClone(clonePackageName, allInstalled)
        val sourceApp = resolveCompatibleSourceApp(existingSeed.targetPackageName, allInstalled)
        val normalizedRemark = newRemark?.trim()?.takeIf { it.isNotEmpty() }
        val updatedDisplayName = formatCloneDisplayName(
            sourceDisplayName = sourceApp.displayName,
            slotNumber = existingSeed.slotNumber,
            batchCount = 1,
            sharedRemark = normalizedRemark,
        )
        val nextSeedVersion = existingSeed.seedVersion + 1
        val preservedProfile = existingSeed.virtualDeviceProfile

        if (currentInstallMode() == InstallMode.SYSTEM_INSTALLER && !platformGateway.canRequestSystemInstalls()) {
            platformGateway.openInstallPermissionSettings()
            return CloneOperationResult(
                sourcePackageName = sourceApp.packageName,
                clonePackageName = existingSeed.clonePackageName,
                slotNumber = existingSeed.slotNumber,
                displayName = updatedDisplayName,
                remark = normalizedRemark,
                apkFile = null,
                signingCertificateSha256 = null,
                virtualDeviceProfile = preservedProfile,
                previousVirtualDeviceProfile = preservedProfile,
                seedVersion = existingSeed.seedVersion,
                installMode = InstallMode.SYSTEM_INSTALLER,
                succeeded = false,
                dataClearMode = DataClearMode.NONE,
                errorMessage = MISSING_INSTALL_PERMISSION_ERROR,
            )
        }

        val sourceIconPng = platformGateway.loadAppIconPng(sourceApp.packageName)

        val artifact = buildSignedCloneArtifact(
            sourceApp = sourceApp,
            slotNumber = existingSeed.slotNumber,
            cloneDisplayName = updatedDisplayName,
            customRemark = normalizedRemark,
            sourceIconPng = sourceIconPng,
            seedVersion = nextSeedVersion,
            virtualDeviceProfileOverride = preservedProfile,
            preserveNullProfileIfLegacy = preservedProfile == null,
            wipeDataOnApply = false,
            resetGeneration = existingSeed.resetGeneration,
        )
        val outcome = dispatchInstall(artifact.apkFile, artifact.clonePackageName)
        return CloneOperationResult(
            sourcePackageName = sourceApp.packageName,
            clonePackageName = artifact.clonePackageName,
            slotNumber = existingSeed.slotNumber,
            displayName = updatedDisplayName,
            remark = normalizedRemark,
            apkFile = artifact.apkFile,
            signingCertificateSha256 = artifact.signingCertificateSha256,
            virtualDeviceProfile = artifact.virtualDeviceProfile,
            previousVirtualDeviceProfile = preservedProfile,
            seedVersion = nextSeedVersion,
            installMode = outcome.mode,
            succeeded = outcome.succeeded,
            dataClearMode = DataClearMode.NONE,
            errorMessage = if (outcome.succeeded) null else outcome.message,
        )
    }

    fun resetCloneDevice(clonePackageName: String): CloneOperationResult {
        val allInstalled = platformGateway.listInstalledApps()
        val (_, existingSeed) = resolveInstalledClone(clonePackageName, allInstalled)
        val sourceApp = resolveCompatibleSourceApp(existingSeed.targetPackageName, allInstalled)
        val preservedRemark = existingSeed.customRemark?.trim()?.takeIf { it.isNotEmpty() }
        val displayName = if (preservedRemark != null) {
            existingSeed.cloneDisplayName
        } else {
            formatCloneDisplayName(
                sourceDisplayName = sourceApp.displayName,
                slotNumber = existingSeed.slotNumber,
                batchCount = 1,
                sharedRemark = null,
            )
        }
        val previousProfile = existingSeed.virtualDeviceProfile
        if (currentInstallMode() == InstallMode.SYSTEM_INSTALLER && !platformGateway.canRequestSystemInstalls()) {
            platformGateway.openInstallPermissionSettings()
            return CloneOperationResult(
                sourcePackageName = sourceApp.packageName,
                clonePackageName = existingSeed.clonePackageName,
                slotNumber = existingSeed.slotNumber,
                displayName = displayName,
                remark = preservedRemark,
                apkFile = null,
                signingCertificateSha256 = null,
                virtualDeviceProfile = previousProfile,
                previousVirtualDeviceProfile = previousProfile,
                seedVersion = existingSeed.seedVersion,
                installMode = InstallMode.SYSTEM_INSTALLER,
                succeeded = false,
                dataClearMode = DataClearMode.NONE,
                errorMessage = MISSING_INSTALL_PERMISSION_ERROR,
            )
        }

        var freshProfile = StubRuntime.generateVirtualDeviceProfile()
        var attempts = 0
        while (
            previousProfile != null &&
            (freshProfile.androidId == previousProfile.androidId || freshProfile.oaid == previousProfile.oaid) &&
            attempts < 4
        ) {
            freshProfile = StubRuntime.generateVirtualDeviceProfile()
            attempts++
        }

        val nextSeedVersion = existingSeed.seedVersion + 1
        val nextResetGeneration = existingSeed.resetGeneration + 1
        val sourceIconPng = platformGateway.loadAppIconPng(sourceApp.packageName)

        val artifact = buildSignedCloneArtifact(
            sourceApp = sourceApp,
            slotNumber = existingSeed.slotNumber,
            cloneDisplayName = displayName,
            customRemark = preservedRemark,
            sourceIconPng = sourceIconPng,
            seedVersion = nextSeedVersion,
            virtualDeviceProfileOverride = freshProfile,
            wipeDataOnApply = true,
            resetGeneration = nextResetGeneration,
        )

        val installOutcome = dispatchInstall(artifact.apkFile, artifact.clonePackageName)
        if (!installOutcome.succeeded) {
            return CloneOperationResult(
                sourcePackageName = sourceApp.packageName,
                clonePackageName = artifact.clonePackageName,
                slotNumber = existingSeed.slotNumber,
                displayName = displayName,
                remark = preservedRemark,
                apkFile = artifact.apkFile,
                signingCertificateSha256 = artifact.signingCertificateSha256,
                virtualDeviceProfile = freshProfile,
                previousVirtualDeviceProfile = previousProfile,
                seedVersion = nextSeedVersion,
                installMode = installOutcome.mode,
                succeeded = false,
                dataClearMode = DataClearMode.NONE,
                errorMessage = installOutcome.message,
            )
        }

        val shizuku = privilegedInstaller
        val clearedByShizuku = if (shizuku != null && shizuku.status() == ShizukuStatus.READY) {
            runCatching { shizuku.clearAppDataSilently(artifact.clonePackageName) }
                .getOrNull()
                ?.succeeded == true
        } else {
            false
        }
        val dataClearMode = if (clearedByShizuku) {
            DataClearMode.SHIZUKU_PM_CLEAR
        } else {
            DataClearMode.DEFERRED_SELF_WIPE
        }

        return CloneOperationResult(
            sourcePackageName = sourceApp.packageName,
            clonePackageName = artifact.clonePackageName,
            slotNumber = existingSeed.slotNumber,
            displayName = displayName,
            remark = preservedRemark,
            apkFile = artifact.apkFile,
            signingCertificateSha256 = artifact.signingCertificateSha256,
            virtualDeviceProfile = freshProfile,
            previousVirtualDeviceProfile = previousProfile,
            seedVersion = nextSeedVersion,
            installMode = installOutcome.mode,
            succeeded = true,
            dataClearMode = dataClearMode,
            errorMessage = null,
        )
    }

    fun upgradeClonesForSource(
        sourcePackageName: String,
        onProgress: (BatchLifecycleProgress) -> Unit = {},
    ): BatchUpgradeResult {
        val allInstalled = platformGateway.listInstalledApps()
        val sourceApp = resolveCompatibleSourceApp(sourcePackageName, allInstalled)
        val targetClones = findInstalledClonesForSource(sourcePackageName, allInstalled)
        val initialMode = currentInstallMode()

        if (targetClones.isEmpty()) {
            return BatchUpgradeResult(
                sourcePackageName = sourceApp.packageName,
                totalCount = 0,
                items = emptyList(),
                installModeUsed = initialMode,
                fellBackToSystemInstaller = false,
            )
        }

        if (initialMode == InstallMode.SYSTEM_INSTALLER && !platformGateway.canRequestSystemInstalls()) {
            platformGateway.openInstallPermissionSettings()
            val failedItems = targetClones.map { (_, seed) ->
                CloneOperationResult(
                    sourcePackageName = sourceApp.packageName,
                    clonePackageName = seed.clonePackageName,
                    slotNumber = seed.slotNumber,
                    displayName = seed.cloneDisplayName,
                    remark = seed.customRemark,
                    apkFile = null,
                    signingCertificateSha256 = null,
                    virtualDeviceProfile = seed.virtualDeviceProfile,
                    previousVirtualDeviceProfile = seed.virtualDeviceProfile,
                    seedVersion = seed.seedVersion,
                    installMode = InstallMode.SYSTEM_INSTALLER,
                    succeeded = false,
                    dataClearMode = DataClearMode.NONE,
                    errorMessage = "请先授予「安装未知应用」权限后再执行无损覆盖升级",
                )
            }
            return BatchUpgradeResult(
                sourcePackageName = sourceApp.packageName,
                totalCount = targetClones.size,
                items = failedItems,
                installModeUsed = InstallMode.SYSTEM_INSTALLER,
                fellBackToSystemInstaller = false,
            )
        }

        val sourceIconPng = platformGateway.loadAppIconPng(sourceApp.packageName)
        val results = ArrayList<CloneOperationResult>(targetClones.size)
        var openedInstallSettingsInBatch = false

        for ((index, entry) in targetClones.withIndex()) {
            val (installedClone, seed) = entry
            val oneBasedIndex = index + 1
            val preservedRemark = seed.customRemark?.trim()?.takeIf { it.isNotEmpty() }
            val displayName = if (preservedRemark != null) {
                seed.cloneDisplayName
            } else {
                formatCloneDisplayName(
                    sourceDisplayName = sourceApp.displayName,
                    slotNumber = seed.slotNumber,
                    batchCount = 1,
                    sharedRemark = null,
                )
            }
            val nextSeedVersion = seed.seedVersion + 1
            val plannedMode = currentInstallMode()

            onProgress(
                BatchLifecycleProgress(
                    operation = BatchLifecycleOperation.OVERLAY_UPGRADE,
                    currentIndex = oneBasedIndex,
                    totalCount = targetClones.size,
                    slotNumber = seed.slotNumber,
                    clonePackageName = installedClone.packageName,
                    cloneDisplayName = displayName,
                    stage = BatchLifecycleStage.PROCESSING,
                    installMode = plannedMode,
                    message = "[$oneBasedIndex/${targetClones.size}] 正在无损覆盖升级「$displayName」（保留登录态与虚拟设备档案）…",
                ),
            )

            val buildResult = runCatching {
                buildSignedCloneArtifact(
                    sourceApp = sourceApp,
                    slotNumber = seed.slotNumber,
                    cloneDisplayName = displayName,
                    customRemark = preservedRemark,
                    sourceIconPng = sourceIconPng,
                    seedVersion = nextSeedVersion,
                    virtualDeviceProfileOverride = seed.virtualDeviceProfile,
                    preserveNullProfileIfLegacy = seed.virtualDeviceProfile == null,
                    wipeDataOnApply = false,
                    resetGeneration = seed.resetGeneration,
                )
            }

            if (buildResult.isFailure) {
                val errMsg = buildResult.exceptionOrNull()?.message ?: "构建覆盖升级安装包失败"
                val failed = CloneOperationResult(
                    sourcePackageName = sourceApp.packageName,
                    clonePackageName = installedClone.packageName,
                    slotNumber = seed.slotNumber,
                    displayName = displayName,
                    remark = preservedRemark,
                    apkFile = null,
                    signingCertificateSha256 = null,
                    virtualDeviceProfile = seed.virtualDeviceProfile,
                    previousVirtualDeviceProfile = seed.virtualDeviceProfile,
                    seedVersion = nextSeedVersion,
                    installMode = plannedMode,
                    succeeded = false,
                    dataClearMode = DataClearMode.NONE,
                    errorMessage = errMsg,
                )
                results += failed
                onProgress(
                    BatchLifecycleProgress(
                        operation = BatchLifecycleOperation.OVERLAY_UPGRADE,
                        currentIndex = oneBasedIndex,
                        totalCount = targetClones.size,
                        slotNumber = seed.slotNumber,
                        clonePackageName = installedClone.packageName,
                        cloneDisplayName = displayName,
                        stage = BatchLifecycleStage.FAILED_ITEM,
                        installMode = plannedMode,
                        message = "[$oneBasedIndex/${targetClones.size}] 「$displayName」覆盖升级构建失败：$errMsg",
                    ),
                )
                continue
            }

            val artifact = buildResult.getOrThrow()
            val outcome = dispatchInstallWithPermissionGuard(
                apkFile = artifact.apkFile,
                clonePackageName = artifact.clonePackageName,
                onPermissionSettingsOpened = { openedInstallSettingsInBatch = true },
                alreadyOpenedPermissionSettings = openedInstallSettingsInBatch,
            )
            val opResult = CloneOperationResult(
                sourcePackageName = sourceApp.packageName,
                clonePackageName = artifact.clonePackageName,
                slotNumber = seed.slotNumber,
                displayName = displayName,
                remark = preservedRemark,
                apkFile = artifact.apkFile,
                signingCertificateSha256 = artifact.signingCertificateSha256,
                virtualDeviceProfile = artifact.virtualDeviceProfile,
                previousVirtualDeviceProfile = seed.virtualDeviceProfile,
                seedVersion = nextSeedVersion,
                installMode = outcome.mode,
                succeeded = outcome.succeeded,
                dataClearMode = DataClearMode.NONE,
                errorMessage = if (outcome.succeeded) null else outcome.message,
            )
            results += opResult

            onProgress(
                BatchLifecycleProgress(
                    operation = BatchLifecycleOperation.OVERLAY_UPGRADE,
                    currentIndex = oneBasedIndex,
                    totalCount = targetClones.size,
                    slotNumber = seed.slotNumber,
                    clonePackageName = artifact.clonePackageName,
                    cloneDisplayName = displayName,
                    stage = if (outcome.succeeded) BatchLifecycleStage.COMPLETED_ITEM else BatchLifecycleStage.FAILED_ITEM,
                    installMode = outcome.mode,
                    message = if (outcome.succeeded) {
                        "[$oneBasedIndex/${targetClones.size}] 已无损同步「$displayName」（槽位 #${seed.slotNumber}）"
                    } else {
                        "[$oneBasedIndex/${targetClones.size}] 「$displayName」覆盖安装未完成：${outcome.message ?: "请检查安装权限"}"
                    },
                ),
            )
        }

        val (resolvedMode, fellBack) = resolveBatchExecutionMode(initialMode, results.map { it.installMode })
        return BatchUpgradeResult(
            sourcePackageName = sourceApp.packageName,
            totalCount = targetClones.size,
            items = results,
            installModeUsed = resolvedMode,
            fellBackToSystemInstaller = fellBack,
        )
    }

    fun uninstallClone(clonePackageName: String): UninstallItemResult {
        require(clonePackageName.startsWith(CLONE_PACKAGE_PREFIX)) {
            "仅支持卸载由 InfiniteCloner 创建的分身实例：$clonePackageName"
        }
        val allInstalled = platformGateway.listInstalledApps()
        val installed = allInstalled.firstOrNull { it.packageName == clonePackageName }
        val seed = installed?.let { readCloneSeedFromApk(it.baseApkPath) }
        val slotNumber = seed?.slotNumber ?: parseSlotNumberFromPackageName(clonePackageName) ?: 0
        val displayName = installed?.displayName?.takeIf { it.isNotBlank() && it != clonePackageName }
            ?: seed?.cloneDisplayName
            ?: clonePackageName

        val outcome = dispatchUninstall(clonePackageName)
        if (outcome.succeeded) {
            cleanupCachedCloneApk(clonePackageName)
        }
        return UninstallItemResult(
            clonePackageName = clonePackageName,
            slotNumber = slotNumber,
            displayName = displayName,
            executionMode = outcome.mode,
            succeeded = outcome.succeeded,
            errorMessage = if (outcome.succeeded) null else outcome.message,
        )
    }

    fun uninstallClonesForSource(
        sourcePackageName: String,
        onProgress: (BatchLifecycleProgress) -> Unit = {},
    ): BatchUninstallResult {
        val allInstalled = platformGateway.listInstalledApps()
        val targetClones = findInstalledClonesForSource(sourcePackageName, allInstalled)
        val initialMode = currentInstallMode()

        if (targetClones.isEmpty()) {
            return BatchUninstallResult(
                sourcePackageName = sourcePackageName,
                totalCount = 0,
                items = emptyList(),
                executionModeUsed = initialMode,
                fellBackToSystemUninstaller = false,
            )
        }

        val results = ArrayList<UninstallItemResult>(targetClones.size)
        for ((index, entry) in targetClones.withIndex()) {
            val (installedClone, seed) = entry
            val oneBasedIndex = index + 1
            val displayName = installedClone.displayName.takeIf { it.isNotBlank() && it != installedClone.packageName }
                ?: seed.cloneDisplayName
            val plannedMode = currentInstallMode()
            val actionLabel = if (plannedMode == InstallMode.SHIZUKU_SILENT) {
                "正在通过 Shizuku 静默卸载"
            } else {
                "正在调起系统卸载确认"
            }

            onProgress(
                BatchLifecycleProgress(
                    operation = BatchLifecycleOperation.UNINSTALL,
                    currentIndex = oneBasedIndex,
                    totalCount = targetClones.size,
                    slotNumber = seed.slotNumber,
                    clonePackageName = installedClone.packageName,
                    cloneDisplayName = displayName,
                    stage = BatchLifecycleStage.PROCESSING,
                    installMode = plannedMode,
                    message = "[$oneBasedIndex/${targetClones.size}] $actionLabel「$displayName」（槽位 #${seed.slotNumber}）…",
                ),
            )

            val outcome = dispatchUninstall(installedClone.packageName)
            if (outcome.succeeded) {
                cleanupCachedCloneApk(installedClone.packageName)
            }
            val itemResult = UninstallItemResult(
                clonePackageName = installedClone.packageName,
                slotNumber = seed.slotNumber,
                displayName = displayName,
                executionMode = outcome.mode,
                succeeded = outcome.succeeded,
                errorMessage = if (outcome.succeeded) null else outcome.message,
            )
            results += itemResult

            onProgress(
                BatchLifecycleProgress(
                    operation = BatchLifecycleOperation.UNINSTALL,
                    currentIndex = oneBasedIndex,
                    totalCount = targetClones.size,
                    slotNumber = seed.slotNumber,
                    clonePackageName = installedClone.packageName,
                    cloneDisplayName = displayName,
                    stage = if (outcome.succeeded) BatchLifecycleStage.COMPLETED_ITEM else BatchLifecycleStage.FAILED_ITEM,
                    installMode = outcome.mode,
                    message = if (outcome.succeeded) {
                        "[$oneBasedIndex/${targetClones.size}] 已卸载「$displayName」（槽位 #${seed.slotNumber}）"
                    } else {
                        "[$oneBasedIndex/${targetClones.size}] 「$displayName」卸载未完成：${outcome.message ?: "已取消或失败"}"
                    },
                ),
            )
        }

        val (resolvedMode, fellBack) = resolveBatchExecutionMode(initialMode, results.map { it.executionMode })
        return BatchUninstallResult(
            sourcePackageName = sourcePackageName,
            totalCount = targetClones.size,
            items = results,
            executionModeUsed = resolvedMode,
            fellBackToSystemUninstaller = fellBack,
        )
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
            virtualDeviceProfile = requireNotNull(artifact.virtualDeviceProfile),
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
        var openedInstallSettingsInBatch = false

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

            val outcome = dispatchInstallWithPermissionGuard(
                apkFile = artifact.apkFile,
                clonePackageName = artifact.clonePackageName,
                onPermissionSettingsOpened = { openedInstallSettingsInBatch = true },
                alreadyOpenedPermissionSettings = openedInstallSettingsInBatch,
            )
            val creationResult = CloneCreationResult(
                sourcePackageName = sourceApp.packageName,
                clonePackageName = artifact.clonePackageName,
                slotNumber = slotNumber,
                displayName = cloneDisplayName,
                apkFile = artifact.apkFile,
                signingCertificateSha256 = artifact.signingCertificateSha256,
                installDispatched = outcome.succeeded,
                virtualDeviceProfile = requireNotNull(artifact.virtualDeviceProfile),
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

        val (resolvedBatchMode, fellBackMidQueue) = resolveBatchExecutionMode(initialMode, items.map { it.installMode })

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

    private fun resolveInstalledClone(
        clonePackageName: String,
        installedApps: List<InstalledSourceApp>,
    ): Pair<InstalledSourceApp, CloneSeed> {
        require(clonePackageName.startsWith(CLONE_PACKAGE_PREFIX)) {
            "目标包名不是 InfiniteCloner 分身实例：$clonePackageName"
        }
        val installed = installedApps.firstOrNull { it.packageName == clonePackageName }
            ?: throw IllegalArgumentException("未找到已安装的分身实例：$clonePackageName")
        val seed = readCloneSeedFromApk(installed.baseApkPath)
            ?: throw IllegalStateException("无法读取分身实例「$clonePackageName」的配置种子（ic_clone_seed.json）")
        return installed to seed
    }

    private fun findInstalledClonesForSource(
        sourcePackageName: String,
        installedApps: List<InstalledSourceApp>,
    ): List<Pair<InstalledSourceApp, CloneSeed>> {
        return installedApps
            .filter { it.packageName.startsWith(CLONE_PACKAGE_PREFIX) }
            .mapNotNull { installed ->
                val seed = readCloneSeedFromApk(installed.baseApkPath) ?: return@mapNotNull null
                if (seed.targetPackageName == sourcePackageName) installed to seed else null
            }
            .sortedBy { it.second.slotNumber }
    }

    private fun buildSignedCloneArtifact(
        sourceApp: InstalledSourceApp,
        slotNumber: Int,
        cloneDisplayName: String,
        customRemark: String?,
        sourceIconPng: ByteArray?,
        seedVersion: Int = 1,
        virtualDeviceProfileOverride: VirtualDeviceProfile? = null,
        preserveNullProfileIfLegacy: Boolean = false,
        wipeDataOnApply: Boolean = false,
        resetGeneration: Int = 0,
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
        val virtualDeviceProfile = when {
            virtualDeviceProfileOverride != null -> virtualDeviceProfileOverride
            preserveNullProfileIfLegacy -> null
            else -> StubRuntime.generateVirtualDeviceProfile()
        }
        val seedJson = CloneSeedCodec.encode(
            CloneSeed(
                seedVersion = seedVersion,
                targetPackageName = sourceApp.packageName,
                sourceDisplayName = sourceApp.displayName,
                clonePackageName = clonePackageName,
                cloneDisplayName = cloneDisplayName,
                slotNumber = slotNumber,
                sourceVersionCode = sourceApp.versionCode,
                createdAtEpochMs = System.currentTimeMillis(),
                virtualDeviceProfile = virtualDeviceProfile,
                customRemark = customRemark,
                wipeDataOnApply = wipeDataOnApply,
                resetGeneration = resetGeneration,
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
        return dispatchInstallWithPermissionGuard(
            apkFile = apkFile,
            clonePackageName = clonePackageName,
            alreadyOpenedPermissionSettings = false,
            onPermissionSettingsOpened = {},
        )
    }

    private fun dispatchInstallWithPermissionGuard(
        apkFile: File,
        clonePackageName: String,
        alreadyOpenedPermissionSettings: Boolean,
        onPermissionSettingsOpened: () -> Unit,
    ): InstallOutcome {
        return dispatchPrivilegedOrFallback(
            silentAction = { it.installSilently(apkFile, clonePackageName) },
            fallbackAction = {
                if (!platformGateway.canRequestSystemInstalls()) {
                    if (!alreadyOpenedPermissionSettings) {
                        platformGateway.openInstallPermissionSettings()
                        onPermissionSettingsOpened()
                    }
                    InstallOutcome(
                        succeeded = false,
                        mode = InstallMode.SYSTEM_INSTALLER,
                        message = MISSING_INSTALL_PERMISSION_ERROR,
                    )
                } else {
                    val dispatched = platformGateway.requestInstallApk(apkFile, clonePackageName)
                    InstallOutcome(
                        succeeded = dispatched,
                        mode = InstallMode.SYSTEM_INSTALLER,
                        message = if (dispatched) null else "系统安装器未完成安装或缺少未知应用安装权限",
                    )
                }
            },
        )
    }

    private fun dispatchUninstall(clonePackageName: String): InstallOutcome {
        return dispatchPrivilegedOrFallback(
            silentAction = { it.uninstallSilently(clonePackageName) },
            fallbackAction = {
                val dispatched = platformGateway.requestUninstallPackage(clonePackageName)
                InstallOutcome(
                    succeeded = dispatched,
                    mode = InstallMode.SYSTEM_INSTALLER,
                    message = if (dispatched) null else "系统卸载器未完成卸载或用户取消操作",
                )
            },
        )
    }

    private inline fun dispatchPrivilegedOrFallback(
        silentAction: (PrivilegedApkInstaller) -> InstallOutcome,
        fallbackAction: () -> InstallOutcome,
    ): InstallOutcome {
        val shizuku = privilegedInstaller
        if (shizuku != null && shizuku.status() == ShizukuStatus.READY) {
            val outcome = runCatching { silentAction(shizuku) }.getOrNull()
            if (outcome != null && !outcome.requiresFallback) {
                return outcome.copy(mode = InstallMode.SHIZUKU_SILENT)
            }
        }
        return fallbackAction()
    }

    private fun resolveBatchExecutionMode(
        initialMode: InstallMode,
        itemModes: List<InstallMode>,
    ): Pair<InstallMode, Boolean> {
        val usedSystem = itemModes.any { it == InstallMode.SYSTEM_INSTALLER }
        val usedShizuku = itemModes.any { it == InstallMode.SHIZUKU_SILENT }
        val resolvedMode = when {
            usedSystem -> InstallMode.SYSTEM_INSTALLER
            usedShizuku -> InstallMode.SHIZUKU_SILENT
            else -> initialMode
        }
        return resolvedMode to (initialMode == InstallMode.SHIZUKU_SILENT && usedSystem)
    }

    private fun cleanupCachedCloneApk(clonePackageName: String) {
        val cachedApk = File(File(storageDir, "apks"), "$clonePackageName.apk")
        if (cachedApk.isFile) {
            runCatching { cachedApk.delete() }
        }
    }

    private fun cleanupAllCachedCloneApks() {
        val apksDir = File(storageDir, "apks")
        if (!apksDir.isDirectory) return
        apksDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.endsWith(".apk")) {
                runCatching { file.delete() }
            }
        }
    }

    private fun parseSlotNumberFromPackageName(clonePackageName: String): Int? {
        val markerIdx = clonePackageName.lastIndexOf(".s")
        if (markerIdx < 0) return null
        return clonePackageName.substring(markerIdx + 2).toIntOrNull()?.takeIf { it >= 1 }
    }

    private data class BuiltCloneArtifact(
        val clonePackageName: String,
        val apkFile: File,
        val signingCertificateSha256: String,
        val virtualDeviceProfile: VirtualDeviceProfile?,
    )

    private fun readCloneSeedFromApk(apkFile: File): CloneSeed? {
        if (!apkFile.isFile) return null
        return runCatching {
            ZipFile(apkFile).use { zip ->
                val entry = zip.getEntry(CLONE_SEED_ASSET_ENTRY) ?: return null
                val json = zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
                CloneSeedCodec.decode(json)
            }
        }.getOrNull()
    }

    private fun evaluateVersionSync(
        installedClone: InstalledSourceApp,
        seed: CloneSeed,
        sourceApp: InstalledSourceApp?,
    ): Triple<CloneVersionSyncStatus, List<String>, Int> {
        if (sourceApp == null) {
            return Triple(CloneVersionSyncStatus.SOURCE_MISSING, emptyList(), 0)
        }
        val safeSourceFgs = sourceApp.foregroundServiceTypes and FGS_TYPE_SPECIAL_USE.inv()
        val requiredPermissions = buildMirroredPermissions(sourceApp.requestedPermissions, safeSourceFgs)
        val existingPermissions = installedClone.requestedPermissions.toSet()
        val addedPermissions = requiredPermissions.filterNot { it in existingPermissions }
        val addedFgs = safeSourceFgs and installedClone.foregroundServiceTypes.inv()

        val status = when {
            addedPermissions.isNotEmpty() || addedFgs != 0 -> CloneVersionSyncStatus.NEEDS_OVERLAY_UPGRADE
            sourceApp.versionCode > seed.sourceVersionCode -> CloneVersionSyncStatus.AUTO_HOT_SYNCED
            else -> CloneVersionSyncStatus.SYNCED
        }
        return Triple(status, addedPermissions, addedFgs)
    }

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
        private const val CLONE_SEED_ASSET_ENTRY = "assets/ic_clone_seed.json"
        private const val MISSING_INSTALL_PERMISSION_ERROR = "请先授予「安装未知应用」权限后再执行覆盖安装"
        private const val MAX_CLONE_CRASH_SUMMARY_CHARS = 8_192

        fun formatVirtualDeviceProfileDigest(profile: VirtualDeviceProfile?): String {
            if (profile == null) return "独立设备档案（首次启动生成）"
            val shortAndroidId = profile.androidId.take(6).uppercase()
            val shortOaid = profile.oaid.take(8).uppercase()
            return "ID:$shortAndroidId · OAID:$shortOaid"
        }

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

