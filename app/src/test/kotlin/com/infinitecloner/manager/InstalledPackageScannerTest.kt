package com.infinitecloner.manager

import com.infinitecloner.core.clone.CloneOrchestrator
import com.infinitecloner.core.clone.InstalledPackageFingerprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class InstalledPackageScannerTest {

    @Test
    fun filtersNonCloneSystemAndNonLaunchableAppsBeforeLoadingDetailsLabelsOrCertificates() {
        val clonePkg = CloneOrchestrator.buildClonePackageName("mark.via", 1)
        val fakeDataSource = FakePackageDataSource(
            launcherPackages = setOf(
                "com.android.settings",
                "mark.via",
                "com.example.vanished",
                CloneOrchestrator.MANAGER_PACKAGE_NAME,
                clonePkg,
            ),
            lightweightPackages = listOf(
                LightweightInstalledPackage(
                    packageName = "com.android.settings",
                    versionName = "15",
                    versionCode = 35L,
                    sourceDir = "/system_ext/priv-app/Settings/Settings.apk",
                    splitSourceDirs = emptyList(),
                    isSystemFlagSet = true,
                ),
                LightweightInstalledPackage(
                    packageName = "com.vendor.framework.res",
                    versionName = "15",
                    versionCode = 35L,
                    sourceDir = "/system/framework/framework-res.apk",
                    splitSourceDirs = emptyList(),
                    isSystemFlagSet = true,
                ),
                LightweightInstalledPackage(
                    packageName = "com.example.background_plugin",
                    versionName = "1.0",
                    versionCode = 1L,
                    sourceDir = "/data/app/plugin/base.apk",
                    splitSourceDirs = emptyList(),
                    isSystemFlagSet = false,
                ),
                LightweightInstalledPackage(
                    packageName = CloneOrchestrator.MANAGER_PACKAGE_NAME,
                    versionName = "1.0.0",
                    versionCode = 1L,
                    sourceDir = "/data/app/manager/base.apk",
                    splitSourceDirs = emptyList(),
                    isSystemFlagSet = false,
                ),
                LightweightInstalledPackage(
                    packageName = "mark.via",
                    versionName = "6.8.0",
                    versionCode = 20251024L,
                    lastUpdateTimeMs = 1_760_000_000_123L,
                    sourceDir = "/data/app/via/base.apk",
                    splitSourceDirs = listOf("/data/app/via/split_arm64.apk"),
                    isSystemFlagSet = false,
                ),
                LightweightInstalledPackage(
                    packageName = "com.example.vanished",
                    versionName = "1.0",
                    versionCode = 1L,
                    sourceDir = "/data/app/vanished/base.apk",
                    splitSourceDirs = emptyList(),
                    isSystemFlagSet = false,
                ),
                LightweightInstalledPackage(
                    packageName = clonePkg,
                    versionName = "1.0.0",
                    versionCode = 1L,
                    lastUpdateTimeMs = 1_760_000_999_456L,
                    sourceDir = "/data/app/clone/base.apk",
                    splitSourceDirs = emptyList(),
                    isSystemFlagSet = false,
                ),
            ),
            detailsByPackage = mapOf(
                "mark.via" to DetailedInstalledPackage(
                    displayName = "Via",
                    requestedPermissions = listOf("android.permission.INTERNET"),
                    foregroundServiceTypes = 0x08,
                    signingCertificateSha256 = "source-cert-must-not-be-loaded",
                ),
                clonePkg to DetailedInstalledPackage(
                    displayName = "Via #1",
                    requestedPermissions = listOf("android.permission.INTERNET"),
                    foregroundServiceTypes = 0x08,
                    signingCertificateSha256 = "deadbeef",
                ),
            ),
        )

        val scanned = InstalledPackageScanner.scan(fakeDataSource)

        assertEquals(1, fakeDataSource.launcherQueryCount)
        assertEquals(1, fakeDataSource.lightweightListCount)

        // Non-clone system apps, non-launchable plugins, and manager package must NEVER trigger detail/label/cert queries
        assertEquals(
            listOf("mark.via" to false, "com.example.vanished" to false, clonePkg to true),
            fakeDataSource.detailQueries,
        )

        assertEquals(2, scanned.size)
        val sourceApp = scanned.single { it.packageName == "mark.via" }
        assertEquals("Via", sourceApp.displayName)
        assertEquals(listOf(File("/data/app/via/split_arm64.apk")), sourceApp.splitApkPaths)
        assertEquals(listOf("android.permission.INTERNET"), sourceApp.requestedPermissions)
        assertEquals(0x08, sourceApp.foregroundServiceTypes)
        assertEquals(1_760_000_000_123L, sourceApp.lastUpdateTimeMs)
        assertNull(sourceApp.signingCertificateSha256)

        val cloneApp = scanned.single { it.packageName == clonePkg }
        assertEquals("Via #1", cloneApp.displayName)
        assertEquals(1_760_000_999_456L, cloneApp.lastUpdateTimeMs)
        assertEquals("deadbeef", cloneApp.signingCertificateSha256)
        assertTrue(scanned.none { it.packageName == "com.android.settings" })
        assertTrue(scanned.none { it.packageName == "com.example.background_plugin" })
    }

    @Test
    fun collectsLightweightFingerprintsWithoutDetailQueriesAndScansSelectedPackagesOnly() {
        val clonePkg = CloneOrchestrator.buildClonePackageName("mark.via", 1)
        val fakeDataSource = FakePackageDataSource(
            launcherPackages = setOf(
                "com.android.settings",
                "mark.via",
                "com.example.unchanged",
                CloneOrchestrator.MANAGER_PACKAGE_NAME,
                clonePkg,
            ),
            lightweightPackages = listOf(
                LightweightInstalledPackage(
                    packageName = "com.android.settings",
                    versionName = "15",
                    versionCode = 35L,
                    sourceDir = "/system_ext/priv-app/Settings/Settings.apk",
                    splitSourceDirs = emptyList(),
                    isSystemFlagSet = true,
                ),
                LightweightInstalledPackage(
                    packageName = "com.example.background_plugin",
                    versionName = "1.0",
                    versionCode = 1L,
                    sourceDir = "/data/app/plugin/base.apk",
                    splitSourceDirs = emptyList(),
                    isSystemFlagSet = false,
                ),
                LightweightInstalledPackage(
                    packageName = CloneOrchestrator.MANAGER_PACKAGE_NAME,
                    versionName = "1.0.0",
                    versionCode = 1L,
                    sourceDir = "/data/app/manager/base.apk",
                    splitSourceDirs = emptyList(),
                    isSystemFlagSet = false,
                ),
                LightweightInstalledPackage(
                    packageName = "mark.via",
                    versionName = "6.9.0",
                    versionCode = 20251101L,
                    lastUpdateTimeMs = 1_760_000_222_000L,
                    sourceDir = "/data/app/via/base.apk",
                    splitSourceDirs = listOf("/data/app/via/split_arm64.apk"),
                    isSystemFlagSet = false,
                ),
                LightweightInstalledPackage(
                    packageName = "com.example.unchanged",
                    versionName = "2.0.0",
                    versionCode = 20L,
                    lastUpdateTimeMs = 1_760_000_111_000L,
                    sourceDir = "/data/app/unchanged/base.apk",
                    splitSourceDirs = emptyList(),
                    isSystemFlagSet = false,
                ),
                LightweightInstalledPackage(
                    packageName = clonePkg,
                    versionName = "1.0.0",
                    versionCode = 1L,
                    lastUpdateTimeMs = 1_760_000_999_456L,
                    sourceDir = "/data/app/clone/base.apk",
                    splitSourceDirs = emptyList(),
                    isSystemFlagSet = false,
                ),
            ),
            detailsByPackage = mapOf(
                "mark.via" to DetailedInstalledPackage(
                    displayName = "Via",
                    requestedPermissions = listOf("android.permission.CAMERA"),
                    foregroundServiceTypes = 0x40,
                    signingCertificateSha256 = "ignored",
                ),
                clonePkg to DetailedInstalledPackage(
                    displayName = "Via #1",
                    requestedPermissions = listOf("android.permission.INTERNET"),
                    foregroundServiceTypes = 0,
                    signingCertificateSha256 = "deadbeef",
                ),
            ),
        )

        val fingerprints = InstalledPackageScanner.collectFingerprints(fakeDataSource)
        assertEquals(
            listOf(
                InstalledPackageFingerprint("mark.via", 20251101L, 1_760_000_222_000L),
                InstalledPackageFingerprint("com.example.unchanged", 20L, 1_760_000_111_000L),
                InstalledPackageFingerprint(clonePkg, 1L, 1_760_000_999_456L),
            ),
            fingerprints,
        )
        assertEquals(1, fakeDataSource.launcherQueryCount)
        assertEquals(1, fakeDataSource.lightweightListCount)
        assertTrue(fakeDataSource.detailQueries.isEmpty())
        assertTrue(fakeDataSource.singlePackageQueries.isEmpty())

        // Empty selection performs zero IPCs
        assertTrue(InstalledPackageScanner.scanSelected(fakeDataSource, emptySet()).isEmpty())
        assertEquals(1, fakeDataSource.launcherQueryCount)
        assertEquals(1, fakeDataSource.lightweightListCount)

        // Selected scan loads ONLY requested packages directly without calling listLightweightPackages again
        val selected = InstalledPackageScanner.scanSelected(fakeDataSource, setOf("mark.via"))
        assertEquals(1, selected.size)
        assertEquals("mark.via", selected.single().packageName)
        assertEquals(listOf("android.permission.CAMERA"), selected.single().requestedPermissions)
        assertEquals(1, fakeDataSource.lightweightListCount)
        assertEquals(listOf("mark.via" to false), fakeDataSource.singlePackageQueries)
    }

    private class FakePackageDataSource(
        private val launcherPackages: Set<String>,
        private val lightweightPackages: List<LightweightInstalledPackage>,
        private val detailsByPackage: Map<String, DetailedInstalledPackage>,
    ) : InstalledPackageDataSource {
        var launcherQueryCount: Int = 0
        var lightweightListCount: Int = 0
        val detailQueries = mutableListOf<Pair<String, Boolean>>()
        val singlePackageQueries = mutableListOf<Pair<String, Boolean>>()

        override fun queryLauncherPackageNames(): Set<String> {
            launcherQueryCount++
            return launcherPackages
        }

        override fun listLightweightPackages(): List<LightweightInstalledPackage> {
            lightweightListCount++
            return lightweightPackages
        }

        override fun loadPackageDetails(
            packageName: String,
            includeSigningCert: Boolean,
        ): DetailedInstalledPackage? {
            detailQueries += packageName to includeSigningCert
            val detail = detailsByPackage[packageName] ?: return null
            return if (includeSigningCert) detail else detail.copy(signingCertificateSha256 = null)
        }

        override fun loadInstalledPackage(
            packageName: String,
            includeSigningCert: Boolean,
        ): com.infinitecloner.core.clone.InstalledSourceApp? {
            singlePackageQueries += packageName to includeSigningCert
            val entry = lightweightPackages.firstOrNull { it.packageName == packageName } ?: return null
            val sourceDir = entry.sourceDir ?: return null
            val isClone = packageName.startsWith(CloneOrchestrator.CLONE_PACKAGE_PREFIX)
            if (!isClone) {
                if (entry.isSystemFlagSet || CloneOrchestrator.isInfiniteClonerPackage(packageName)) return null
                if (packageName !in launcherPackages) return null
            }
            val detail = detailsByPackage[packageName] ?: return null
            return com.infinitecloner.core.clone.InstalledSourceApp(
                packageName = packageName,
                displayName = detail.displayName,
                versionName = entry.versionName,
                versionCode = entry.versionCode,
                baseApkPath = File(sourceDir),
                splitApkPaths = entry.splitSourceDirs.map(::File),
                requestedPermissions = detail.requestedPermissions,
                foregroundServiceTypes = detail.foregroundServiceTypes,
                isSystemApp = false,
                signingCertificateSha256 = if (includeSigningCert) detail.signingCertificateSha256 else null,
                lastUpdateTimeMs = entry.lastUpdateTimeMs,
            )
        }
    }
}
