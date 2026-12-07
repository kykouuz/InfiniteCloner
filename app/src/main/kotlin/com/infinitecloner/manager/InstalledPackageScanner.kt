package com.infinitecloner.manager

import com.infinitecloner.core.clone.CloneOrchestrator
import com.infinitecloner.core.clone.InstalledSourceApp
import java.io.File

internal data class LightweightInstalledPackage(
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val sourceDir: String?,
    val splitSourceDirs: List<String>,
    val isSystemFlagSet: Boolean,
)

internal data class DetailedInstalledPackage(
    val displayName: String,
    val requestedPermissions: List<String>,
    val foregroundServiceTypes: Int,
    val signingCertificateSha256: String?,
    val baseApkPath: File? = null,
    val splitApkPaths: List<File>? = null,
)

internal interface InstalledPackageDataSource {
    fun queryLauncherPackageNames(): Set<String>
    fun listLightweightPackages(): List<LightweightInstalledPackage>
    fun loadPackageDetails(packageName: String, includeSigningCert: Boolean): DetailedInstalledPackage?
}

/**
 * Enumerates installed packages using a single launcher-intent query and lightweight flags=0 list,
 * filtering out non-clone system packages and non-launchable packages before requesting
 * permissions, services, labels, or signing certificates.
 */
internal object InstalledPackageScanner {

    fun scan(dataSource: InstalledPackageDataSource): List<InstalledSourceApp> {
        val launchablePackages = dataSource.queryLauncherPackageNames()
        val lightweightPackages = dataSource.listLightweightPackages()
        val results = ArrayList<InstalledSourceApp>()

        for (entry in lightweightPackages) {
            val sourceDir = entry.sourceDir ?: continue
            val pkg = entry.packageName
            val isClone = pkg.startsWith(CloneOrchestrator.CLONE_PACKAGE_PREFIX)
            if (!isClone) {
                if (entry.isSystemFlagSet) continue
                if (pkg == CloneOrchestrator.MANAGER_PACKAGE_NAME ||
                    pkg == CloneOrchestrator.STUB_TEMPLATE_PACKAGE
                ) {
                    continue
                }
                if (pkg !in launchablePackages) continue
            }

            val details = dataSource.loadPackageDetails(
                packageName = pkg,
                includeSigningCert = isClone,
            ) ?: continue

            results += InstalledSourceApp(
                packageName = pkg,
                displayName = details.displayName,
                versionName = entry.versionName,
                versionCode = entry.versionCode,
                baseApkPath = details.baseApkPath ?: File(sourceDir),
                splitApkPaths = details.splitApkPaths ?: entry.splitSourceDirs.map(::File),
                requestedPermissions = details.requestedPermissions,
                foregroundServiceTypes = details.foregroundServiceTypes,
                isSystemApp = false,
                signingCertificateSha256 = details.signingCertificateSha256,
            )
        }
        return results
    }
}
