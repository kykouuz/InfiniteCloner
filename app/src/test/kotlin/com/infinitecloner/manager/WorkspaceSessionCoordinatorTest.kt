package com.infinitecloner.manager

import com.infinitecloner.core.clone.AbiCompatibility
import com.infinitecloner.core.clone.BatchCloneResult
import com.infinitecloner.core.clone.CloneVersionSyncStatus
import com.infinitecloner.core.clone.InstallMode
import com.infinitecloner.core.clone.InstalledCloneGroup
import com.infinitecloner.core.clone.InstalledCloneInfo
import com.infinitecloner.core.clone.ManagerWorkspaceSnapshot
import com.infinitecloner.core.clone.SourceAppCatalogItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceSessionCoordinatorTest {

    @Test
    fun coldStartUsesCachedSnapshotWithoutTriggeringLiveScanAndFallsBackOnMissOrError() {
        val cachedSnapshot = sampleSnapshot(includeVanishedApp = false)
        var liveScanCalls = 0
        var cachedValue: ManagerWorkspaceSnapshot? = cachedSnapshot
        var throwOnCacheRead = false

        val coordinator = WorkspaceSessionCoordinator(
            readCachedSnapshot = {
                if (throwOnCacheRead) error("corrupt db")
                cachedValue
            },
            refreshLiveSnapshot = {
                liveScanCalls++
                sampleSnapshot(includeVanishedApp = true)
            },
            checkPackageInstalled = { true },
        )

        // Cache hit: zero live scans, onBeforeLiveScan not invoked
        var beforeScanCallbacks = 0
        val hit = coordinator.loadInitial { beforeScanCallbacks++ }
        assertEquals(WorkspaceLoadResult(cachedSnapshot, fromCache = true), hit)
        assertEquals(0, beforeScanCallbacks)
        assertEquals(0, liveScanCalls)

        // Cache error: safely falls back to live scan
        throwOnCacheRead = true
        val afterError = coordinator.loadInitial { beforeScanCallbacks++ }
        assertEquals(1, beforeScanCallbacks)
        assertEquals(1, liveScanCalls)
        assertEquals(false, afterError.fromCache)
        assertTrue(afterError.snapshot.sourceApps.any { it.packageName == "com.vanished.app" })

        // Cache miss -> falls back to live scan
        throwOnCacheRead = false
        cachedValue = null
        val afterMiss = coordinator.loadInitial { beforeScanCallbacks++ }
        assertEquals(2, beforeScanCallbacks)
        assertEquals(2, liveScanCalls)
        assertEquals(false, afterMiss.fromCache)
        assertTrue(afterMiss.snapshot.sourceApps.any { it.packageName == "com.vanished.app" })
    }

    @Test
    fun staleClickGuardDetectsExternallyUninstalledEntriesAndRefreshesSnapshot() {
        val installedPackages = mutableSetOf("mark.via", "com.infinitecloner.clone.mark_via.s1")
        var liveScanCalls = 0
        val cleanedSnapshot = sampleSnapshot(includeVanishedApp = false)

        val coordinator = WorkspaceSessionCoordinator(
            readCachedSnapshot = { sampleSnapshot(includeVanishedApp = true) },
            refreshLiveSnapshot = {
                liveScanCalls++
                cleanedSnapshot
            },
            checkPackageInstalled = { pkg -> pkg in installedPackages },
        )

        // Present source app does not trigger refresh
        val okSource = coordinator.verifyPackagePresenceOrRefresh(
            PackagePresenceRequirement.AllRequired(
                listOf(RequiredPackage("mark.via", "Via")),
            ),
        )
        assertEquals(PackagePresenceResult.Present, okSource)
        assertEquals(0, liveScanCalls)

        // Clicking an externally uninstalled source app triggers refresh and returns friendly display name
        val missingSource = coordinator.verifyPackagePresenceOrRefresh(
            PackagePresenceRequirement.AllRequired(
                listOf(RequiredPackage("com.vanished.app", "已卸载应用")),
            ),
        )
        assertEquals(
            PackagePresenceResult.MissingAndRefreshed("已卸载应用", cleanedSnapshot),
            missingSource,
        )
        assertEquals(1, liveScanCalls)

        // Clicking edit-remark / reset when clone is present but source app was uninstalled externally
        installedPackages.remove("mark.via")
        val missingGroupSource = coordinator.verifyPackagePresenceOrRefresh(
            PackagePresenceRequirement.AllRequired(
                listOf(
                    RequiredPackage("com.infinitecloner.clone.mark_via.s1", "Via #1"),
                    RequiredPackage("mark.via", "Via"),
                ),
            ),
        )
        assertEquals(
            PackagePresenceResult.MissingAndRefreshed("Via", cleanedSnapshot),
            missingGroupSource,
        )
        assertEquals(2, liveScanCalls)

        // Group uninstall when all clones in the group were already uninstalled externally
        installedPackages.remove("com.infinitecloner.clone.mark_via.s1")
        val missingGroupClones = coordinator.verifyPackagePresenceOrRefresh(
            PackagePresenceRequirement.GroupAction(
                source = RequiredPackage("mark.via", "Via"),
                requireSourceInstalled = false,
                clonePackageNames = listOf("com.infinitecloner.clone.mark_via.s1"),
            ),
        )
        assertEquals(
            PackagePresenceResult.MissingAndRefreshed("Via的分身实例", cleanedSnapshot),
            missingGroupClones,
        )
        assertEquals(3, liveScanCalls)
    }

    @Test
    fun lifecycleExecutionAlwaysTriggersLiveRefreshAfterSuccessCancelFailureOrException() {
        var liveScanCalls = 0
        val updatedSnapshot = sampleSnapshot(includeVanishedApp = false)
        val coordinator = WorkspaceSessionCoordinator(
            readCachedSnapshot = { null },
            refreshLiveSnapshot = {
                liveScanCalls++
                updatedSnapshot
            },
            checkPackageInstalled = { true },
        )

        // Success
        val successOutcome = coordinator.executeOperationAndRefresh {
            BatchCloneResult(
                sourcePackageName = "mark.via",
                requestedCount = 1,
                allocatedSlots = listOf(1),
                items = emptyList(),
                installModeUsed = InstallMode.SHIZUKU_SILENT,
            )
        }
        assertTrue(successOutcome.result.isSuccess)
        assertEquals(updatedSnapshot, successOutcome.refreshedSnapshot)
        assertEquals(1, liveScanCalls)

        // User cancelled mid-batch
        val cancelOutcome = coordinator.executeOperationAndRefresh {
            BatchCloneResult(
                sourcePackageName = "mark.via",
                requestedCount = 3,
                allocatedSlots = listOf(1, 2, 3),
                items = emptyList(),
                installModeUsed = InstallMode.SYSTEM_INSTALLER,
                cancelled = true,
            )
        }
        assertTrue(cancelOutcome.result.isSuccess)
        assertEquals(true, cancelOutcome.result.getOrThrow().cancelled)
        assertEquals(updatedSnapshot, cancelOutcome.refreshedSnapshot)
        assertEquals(2, liveScanCalls)

        // Thrown failure
        val errorOutcome = coordinator.executeOperationAndRefresh<Unit> {
            throw IllegalStateException("install failed")
        }
        assertTrue(errorOutcome.result.isFailure)
        assertEquals(updatedSnapshot, errorOutcome.refreshedSnapshot)
        assertEquals(3, liveScanCalls)
    }

    private fun sampleSnapshot(includeVanishedApp: Boolean): ManagerWorkspaceSnapshot {
        val sources = buildList {
            add(
                SourceAppCatalogItem(
                    packageName = "mark.via",
                    displayName = "Via",
                    versionName = "6.8.0",
                    versionCode = 100L,
                    abiCompatibility = AbiCompatibility.COMPATIBLE,
                    installedCloneCount = 1,
                    lastUpdateTimeMs = 1_760_000_000L,
                ),
            )
            if (includeVanishedApp) {
                add(
                    SourceAppCatalogItem(
                        packageName = "com.vanished.app",
                        displayName = "已卸载应用",
                        versionName = "1.0.0",
                        versionCode = 1L,
                        abiCompatibility = AbiCompatibility.COMPATIBLE,
                        lastUpdateTimeMs = 1_760_000_001L,
                    ),
                )
            }
        }
        val groups = listOf(
            InstalledCloneGroup(
                sourcePackageName = "mark.via",
                sourceDisplayName = "Via",
                sourceVersionName = "6.8.0",
                sourceVersionCode = 100L,
                isSourceInstalled = true,
                clones = listOf(
                    InstalledCloneInfo(
                        sourcePackageName = "mark.via",
                        sourceDisplayName = "Via",
                        clonePackageName = "com.infinitecloner.clone.mark_via.s1",
                        displayName = "Via #1",
                        slotNumber = 1,
                        remark = null,
                        seedVersion = 1,
                        builtForSourceVersionCode = 100L,
                        currentSourceVersionCode = 100L,
                        currentSourceVersionName = "6.8.0",
                        virtualDeviceProfile = null,
                        profileDigest = "独立设备档案",
                        syncStatus = CloneVersionSyncStatus.SYNCED,
                        cloneVersionCode = 1L,
                        lastUpdateTimeMs = 1_760_000_500L,
                    ),
                ),
                needsOverlayUpgrade = false,
                hasVersionUpdate = false,
                pendingUpgradeCount = 0,
                sourceLastUpdateTimeMs = 1_760_000_000L,
            ),
        )
        return ManagerWorkspaceSnapshot(
            signingCertificateSha256 = "abcd".repeat(16),
            cloneGroups = groups,
            sourceApps = sources,
        )
    }
}
