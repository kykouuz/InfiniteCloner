package com.infinitecloner.core.runtime

import java.io.File

object StubRuntime {
    private const val STATE_FILE_NAME = "ic_clone_state.json"

    fun bootstrap(
        seedJson: String?,
        privateStorageDir: File,
        additionalDataDirsToWipe: List<File> = emptyList(),
        sourceAppProbe: (targetPackageName: String) -> SourceAppRuntimeInfo?,
    ): BootstrapDecision {
        privateStorageDir.mkdirs()
        val stateFile = File(privateStorageDir, STATE_FILE_NAME)
        val (seed, performedSelfWipe) = loadOrPersistSeed(
            seedJson = seedJson,
            privateStorageDir = privateStorageDir,
            stateFile = stateFile,
            additionalDataDirsToWipe = additionalDataDirsToWipe,
        ) ?: return BootstrapDecision.ShowStartupError(
            title = "分身初始化失败",
            sanitizedSummary = "未找到有效的分身引导配置（ic_clone_seed.json）",
            crashLogFile = null,
        )

        val sourceInfo = sourceAppProbe(seed.targetPackageName)
        if (sourceInfo == null) {
            return BootstrapDecision.ShowRecoveryGuide(
                targetPackageName = seed.targetPackageName,
                sourceDisplayName = seed.sourceDisplayName,
                cloneDisplayName = seed.cloneDisplayName,
                slotNumber = seed.slotNumber,
                title = "正版源应用未安装",
                message = buildString {
                    append("当前分身实例「").append(seed.cloneDisplayName).append("」（分身槽位 #")
                    append(seed.slotNumber).append("）依赖官方正版源应用「")
                    append(seed.sourceDisplayName).append("」（").append(seed.targetPackageName)
                    append("）才能运行。\n\n")
                    append("请前往应用商店重新安装官方正版「").append(seed.sourceDisplayName)
                    append("」，然后返回此处重新启动。\n")
                    append("放心：本分身实例的本地数据与登录状态均完整保留，无需卸载本分身。")
                },
            )
        }

        val profile = requireNotNull(seed.virtualDeviceProfile) {
            "Resolved clone seed must carry a persisted VirtualDeviceProfile"
        }
        return BootstrapDecision.LaunchSourceApp(
            seed = seed,
            sourceInfo = sourceInfo,
            virtualDeviceProfile = profile,
            performedSelfWipe = performedSelfWipe,
        )
    }

    fun recordCrash(
        privateStorageDir: File,
        threadName: String,
        throwable: Throwable,
        clonePackageName: String,
        targetPackageName: String?,
    ): CrashRecord {
        return CrashLogStore.record(
            privateStorageDir = privateStorageDir,
            threadName = threadName,
            throwable = throwable,
            clonePackageName = clonePackageName,
            targetPackageName = targetPackageName,
        )
    }

    fun readLatestCrashSummary(privateStorageDir: File): String? {
        return CrashLogStore.readLatest(privateStorageDir)
    }

    fun readLatestCrashSnapshot(privateStorageDir: File): CrashSummarySnapshot? {
        return CrashLogStore.readLatestSnapshot(privateStorageDir)
    }

    fun sanitizeDiagnosticText(raw: String): String {
        return CrashLogStore.sanitize(raw)
    }

    fun resolveStoragePath(path: String, context: CloneStoragePolicyContext): PathResolution {
        return PathRedirectionPolicy.resolve(path, context)
    }

    fun nativeRedirectRules(context: CloneStoragePolicyContext): List<NativePathRedirectRule> {
        return PathRedirectionPolicy.nativeRules(context)
    }

    fun resolvePackageInfoQuery(
        queriedPackageName: String,
        context: CloneIdentityContext,
    ): PackageQueryResolution {
        return DualFaceIdentityPolicy.resolvePackageInfoQuery(queriedPackageName, context)
    }

    fun resolveSystemServiceCallerPackage(
        serviceInterface: String,
        methodName: String,
        passedPackageName: String?,
        context: CloneIdentityContext,
    ): String? {
        return DualFaceIdentityPolicy.resolveSystemServiceCallerPackage(
            serviceInterface = serviceInterface,
            methodName = methodName,
            passedPackageName = passedPackageName,
            context = context,
        )
    }

    fun resolveAttributionChain(
        chain: List<AttributionSourceEntry>,
        context: CloneIdentityContext,
    ): List<AttributionSourceEntry> {
        return DualFaceIdentityPolicy.resolveAttributionChain(chain, context)
    }

    fun resolveProviderAuthority(
        authority: String,
        ownedSourceAuthorities: Set<String>,
        context: CloneIdentityContext,
    ): String {
        return DualFaceIdentityPolicy.resolveProviderAuthority(authority, ownedSourceAuthorities, context)
    }

    fun generateVirtualDeviceProfile(): VirtualDeviceProfile {
        return VirtualDeviceProfileGenerator.generate()
    }

    fun resolveSettingsCall(
        authority: String?,
        method: String?,
        key: String?,
        profile: VirtualDeviceProfile,
    ): DeviceIdentifierDecision {
        return DeviceIdentifierPolicy.resolveSettingsCall(authority, method, key, profile)
    }

    fun resolveDeviceIdentifierQuery(
        authority: String?,
        path: String?,
        selection: String?,
        selectionArgs: List<String>?,
        projection: List<String>?,
        profile: VirtualDeviceProfile,
    ): DeviceIdentifierCursorDecision {
        return DeviceIdentifierPolicy.resolveDeviceIdentifierQuery(
            authority = authority,
            path = path,
            selection = selection,
            selectionArgs = selectionArgs,
            projection = projection,
            profile = profile,
        )
    }

    fun resolveDeviceIdentifierServiceCall(
        serviceInterface: String,
        methodName: String,
        profile: VirtualDeviceProfile,
    ): DeviceIdentifierDecision {
        return DeviceIdentifierPolicy.resolveDeviceIdentifierServiceCall(serviceInterface, methodName, profile)
    }

    fun resolveSourceApkLoadPlan(sourceInfo: SourceAppRuntimeInfo): SourceApkLoadPlan {
        return SourceApkLoadPlanner.resolve(sourceInfo)
    }

    private fun loadOrPersistSeed(
        seedJson: String?,
        privateStorageDir: File,
        stateFile: File,
        additionalDataDirsToWipe: List<File>,
    ): Pair<CloneSeed, Boolean>? {
        val assetSeed = seedJson?.takeIf { it.isNotBlank() }?.let { CloneSeedCodec.decode(it) }
        val persistedSeed = if (stateFile.isFile) {
            runCatching { CloneSeedCodec.decode(stateFile.readText(Charsets.UTF_8)) }.getOrNull()
        } else {
            null
        }

        return when {
            assetSeed != null && (
                persistedSeed == null ||
                    assetSeed.seedVersion > persistedSeed.seedVersion ||
                    assetSeed.resetGeneration > persistedSeed.resetGeneration
                ) -> {
                val shouldSelfWipe = when {
                    persistedSeed == null -> assetSeed.wipeDataOnApply || assetSeed.resetGeneration > 0
                    else -> assetSeed.wipeDataOnApply || assetSeed.resetGeneration > persistedSeed.resetGeneration
                }
                if (shouldSelfWipe) {
                    wipeDirectoryContents(privateStorageDir)
                    for (extraDir in additionalDataDirsToWipe) {
                        wipeDirectoryContents(extraDir)
                    }
                    privateStorageDir.mkdirs()
                }
                val resolvedProfile = assetSeed.virtualDeviceProfile
                    ?: (if (!shouldSelfWipe) persistedSeed?.virtualDeviceProfile else null)
                    ?: generateVirtualDeviceProfile()
                val persistedNext = assetSeed.copy(
                    virtualDeviceProfile = resolvedProfile,
                    wipeDataOnApply = false,
                )
                stateFile.writeText(CloneSeedCodec.encode(persistedNext), Charsets.UTF_8)
                persistedNext to shouldSelfWipe
            }
            persistedSeed != null -> {
                val resolved = if (persistedSeed.virtualDeviceProfile != null) {
                    persistedSeed
                } else {
                    val backfilled = persistedSeed.copy(
                        virtualDeviceProfile = assetSeed?.virtualDeviceProfile ?: generateVirtualDeviceProfile(),
                        wipeDataOnApply = false,
                    )
                    stateFile.writeText(CloneSeedCodec.encode(backfilled), Charsets.UTF_8)
                    backfilled
                }
                resolved to false
            }
            else -> null
        }
    }

    private fun wipeDirectoryContents(dir: File) {
        if (!dir.exists() || !dir.isDirectory) return
        dir.listFiles()?.forEach { child ->
            runCatching { child.deleteRecursively() }
        }
    }
}
