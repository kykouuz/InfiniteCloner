package com.infinitecloner.manager

import com.infinitecloner.core.clone.CloneOrchestrator
import com.infinitecloner.core.clone.InstalledPackageFingerprint
import com.infinitecloner.core.clone.InstalledSourceApp
import java.io.File

internal data class LightweightInstalledPackage(
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val sourceDir: String?,
    val splitSourceDirs: List<String>,
    val isSystemFlagSet: Boolean,
    val lastUpdateTimeMs: Long = 0L,
)

internal data class DetailedInstalledPackage(
    val displayName: String,
    val requestedPermissions: List<String>,
    val foregroundServiceTypes: Int,
    val signingCertificateSha256: String?,
)

internal interface InstalledPackageDataSource {
    fun queryLauncherPackageNames(): Set<String>
    fun listLightweightPackages(): List<LightweightInstalledPackage>
    fun loadPackageDetails(packageName: String, includeSigningCert: Boolean): DetailedInstalledPackage?
    fun loadInstalledPackage(packageName: String, includeSigningCert: Boolean): InstalledSourceApp?
}

/**
 * Enumerates installed packages using a single launcher-intent query and lightweight flags=0 list,
 * filtering out non-clone system packages and non-launchable packages before requesting
 * permissions, services, labels, or signing certificates.
 */
internal object InstalledPackageScanner {

    fun collectFingerprints(dataSource: InstalledPackageDataSource): List<InstalledPackageFingerprint> {
        val launchablePackages = dataSource.queryLauncherPackageNames()
        val lightweightPackages = dataSource.listLightweightPackages()
        val results = ArrayList<InstalledPackageFingerprint>()
        for (entry in lightweightPackages) {
            if (!isEligibleCandidate(entry, launchablePackages)) continue
            results += InstalledPackageFingerprint(
                packageName = entry.packageName,
                versionCode = entry.versionCode,
                lastUpdateTimeMs = entry.lastUpdateTimeMs,
            )
        }
        return results
    }

    fun scanSelected(
        dataSource: InstalledPackageDataSource,
        packageNames: Set<String>,
    ): List<InstalledSourceApp> {
        if (packageNames.isEmpty()) return emptyList()
        val results = ArrayList<InstalledSourceApp>(packageNames.size)
        for (pkg in packageNames) {
            val isClone = pkg.startsWith(CloneOrchestrator.CLONE_PACKAGE_PREFIX)
            val loaded = dataSource.loadInstalledPackage(pkg, includeSigningCert = isClone) ?: continue
            results += loaded
        }
        return results
    }

    fun scan(dataSource: InstalledPackageDataSource): List<InstalledSourceApp> {
        val launchablePackages = dataSource.queryLauncherPackageNames()
        val lightweightPackages = dataSource.listLightweightPackages()
        val results = ArrayList<InstalledSourceApp>()

        for (entry in lightweightPackages) {
            if (!isEligibleCandidate(entry, launchablePackages)) continue
            val pkg = entry.packageName
            val sourceDir = entry.sourceDir ?: continue
            val isClone = pkg.startsWith(CloneOrchestrator.CLONE_PACKAGE_PREFIX)
            val details = dataSource.loadPackageDetails(
                packageName = pkg,
                includeSigningCert = isClone,
            ) ?: continue

            results += InstalledSourceApp(
                packageName = pkg,
                displayName = details.displayName,
                versionName = entry.versionName,
                versionCode = entry.versionCode,
                baseApkPath = File(sourceDir),
                splitApkPaths = entry.splitSourceDirs.map(::File),
                requestedPermissions = details.requestedPermissions,
                foregroundServiceTypes = details.foregroundServiceTypes,
                isSystemApp = false,
                signingCertificateSha256 = details.signingCertificateSha256,
                lastUpdateTimeMs = entry.lastUpdateTimeMs,
            )
        }
        return results
    }

    private fun isEligibleCandidate(
        entry: LightweightInstalledPackage,
        launchablePackages: Set<String>,
    ): Boolean {
        if (entry.sourceDir == null) return false
        val pkg = entry.packageName
        if (pkg.startsWith(CloneOrchestrator.CLONE_PACKAGE_PREFIX)) return true
        if (entry.isSystemFlagSet) return false
        if (CloneOrchestrator.isInfiniteClonerPackage(pkg)) return false
        return pkg in launchablePackages
    }
}
