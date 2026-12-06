package com.infinitecloner.core.clone

import com.infinitecloner.core.runtime.CloneSeed
import com.infinitecloner.core.runtime.StubRuntime
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal object DiagnosticsReportBuilder {
    private const val MAX_CLONE_CRASH_SUMMARY_CHARS = 8_192

    fun inspectSigningKeyCompatibility(
        activeKey: SigningKeySummary,
        allInstalled: List<InstalledSourceApp>,
    ): SigningKeyCompatibilitySummary {
        val installedClones = allInstalled.filter { it.packageName.startsWith(CloneOrchestrator.CLONE_PACKAGE_PREFIX) }
        var matchingCount = 0
        val mismatched = mutableListOf<String>()

        for (clone in installedClones) {
            when (matchesManagerSignature(clone.signingCertificateSha256, activeKey.sha256Fingerprint)) {
                true -> matchingCount++
                false -> mismatched += clone.packageName
                null -> Unit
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
        keySummary: SigningKeySummary,
        shizukuStatus: ShizukuStatus,
        allInstalled: List<InstalledSourceApp>,
        readSeed: (File) -> CloneSeed?,
        parseSlotNumber: (String) -> Int?,
        readCrashPayload: (String) -> CloneCrashLogPayload?,
        nowEpochMs: Long,
    ): DiagnosticsReport {
        val sourceNamesByPkg = allInstalled
            .filterNot { it.isSystemApp }
            .filterNot { CloneOrchestrator.isInfiniteClonerPackage(it.packageName) }
            .associate { it.packageName to it.displayName }

        val cloneApps = allInstalled
            .filter { it.packageName.startsWith(CloneOrchestrator.CLONE_PACKAGE_PREFIX) }
            .sortedBy { it.packageName }

        val items = cloneApps.map { installedClone ->
            val seed = readSeed(installedClone.baseApkPath)
            val sourcePkg = seed?.targetPackageName ?: "unknown"
            val sourceDisplay = sourceNamesByPkg[sourcePkg] ?: seed?.sourceDisplayName ?: sourcePkg
            val cloneDisplay = installedClone.displayName.takeIf {
                it.isNotBlank() && it != installedClone.packageName
            } ?: seed?.cloneDisplayName ?: installedClone.packageName
            val slot = seed?.slotNumber ?: parseSlotNumber(installedClone.packageName) ?: 0
            val certMatch = matchesManagerSignature(
                cloneCertSha256 = installedClone.signingCertificateSha256,
                managerCertSha256 = keySummary.sha256Fingerprint,
            )

            val crashPayload = runCatching { readCrashPayload(installedClone.packageName) }.getOrNull()
            val sanitizedCrash = crashPayload?.rawSummary
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { StubRuntime.sanitizeDiagnosticText(it).take(MAX_CLONE_CRASH_SUMMARY_CHARS) }
            val resolvedStatus = when {
                sanitizedCrash != null -> CloneCrashReadStatus.CRASH_FOUND
                crashPayload?.status == CloneCrashReadStatus.LEGACY_UPGRADE_REQUIRED ->
                    CloneCrashReadStatus.LEGACY_UPGRADE_REQUIRED
                crashPayload?.status == CloneCrashReadStatus.READ_FAILED ->
                    CloneCrashReadStatus.READ_FAILED
                else -> CloneCrashReadStatus.NO_CRASH_RECORDED
            }

            CloneCrashDiagnosticItem(
                clonePackageName = installedClone.packageName,
                cloneDisplayName = cloneDisplay,
                sourcePackageName = sourcePkg,
                sourceDisplayName = sourceDisplay,
                slotNumber = slot,
                signatureMatchesManager = certMatch,
                sanitizedCrashSummary = sanitizedCrash,
                crashRecordedAtEpochMs = if (sanitizedCrash != null) crashPayload?.recordedAtEpochMs else null,
                crashReadStatus = resolvedStatus,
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
            copyableSanitizedText = StubRuntime.sanitizeDiagnosticText(rawReportText),
        )
    }

    private fun matchesManagerSignature(
        cloneCertSha256: String?,
        managerCertSha256: String,
    ): Boolean? {
        val normalized = cloneCertSha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        return normalized == managerCertSha256.trim().lowercase()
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
                    val crashTag = when (item.crashReadStatus) {
                        CloneCrashReadStatus.CRASH_FOUND -> "有崩溃摘要"
                        CloneCrashReadStatus.NO_CRASH_RECORDED -> "无异常记录"
                        CloneCrashReadStatus.LEGACY_UPGRADE_REQUIRED -> "旧版分身(无损覆盖升级后支持读取崩溃日志)"
                        CloneCrashReadStatus.READ_FAILED -> "崩溃日志读取失败"
                    }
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
}
