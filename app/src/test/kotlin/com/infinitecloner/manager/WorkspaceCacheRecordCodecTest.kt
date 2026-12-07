package com.infinitecloner.manager

import com.infinitecloner.core.clone.AbiCompatibility
import com.infinitecloner.core.clone.CloneManifestCapabilities
import com.infinitecloner.core.clone.CloneVersionSyncStatus
import com.infinitecloner.core.clone.InstalledCloneGroup
import com.infinitecloner.core.clone.InstalledCloneInfo
import com.infinitecloner.core.clone.ManagerWorkspaceSnapshot
import com.infinitecloner.core.clone.SourceAppCatalogItem
import com.infinitecloner.core.clone.WorkspaceCacheDelta
import com.infinitecloner.core.runtime.VirtualDeviceProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class WorkspaceCacheRecordCodecTest {

    @Test
    fun roundTripsFullWorkspaceSnapshotWithMetadataAndRestoresDeterministicOrder() {
        val profile = VirtualDeviceProfile(
            androidId = "1234567890abcdef",
            oaid = "oaid-00112233",
            vaid = "vaid-44556677",
            aaid = "aaid-8899aabb",
            hardwareSerial = "SER-001",
        )
        val clone1 = InstalledCloneInfo(
            sourcePackageName = "mark.via",
            sourceDisplayName = "Via",
            clonePackageName = "com.infinitecloner.clone.mark_via_11223344.s1",
            displayName = "Via #1",
            slotNumber = 1,
            remark = null,
            seedVersion = 2,
            builtForSourceVersionCode = 100L,
            currentSourceVersionCode = 105L,
            currentSourceVersionName = "6.8.1",
            virtualDeviceProfile = profile,
            profileDigest = "ID:123456 · OAID:OAID-001",
            syncStatus = CloneVersionSyncStatus.NEEDS_OVERLAY_UPGRADE,
            addedPermissions = listOf("android.permission.CAMERA", "android.permission.POST_NOTIFICATIONS"),
            addedForegroundServiceTypes = 0x08,
            cloneVersionCode = 3L,
            lastUpdateTimeMs = 1_760_111_222_333L,
            installedCapabilities = CloneManifestCapabilities(
                requestedPermissions = listOf("android.permission.INTERNET"),
                foregroundServiceTypes = 0,
            ),
        )
        val clone2 = InstalledCloneInfo(
            sourcePackageName = "mark.via",
            sourceDisplayName = "Via",
            clonePackageName = "com.infinitecloner.clone.mark_via_11223344.s2",
            displayName = "工作小号",
            slotNumber = 2,
            remark = "工作小号",
            seedVersion = 1,
            builtForSourceVersionCode = 105L,
            currentSourceVersionCode = 105L,
            currentSourceVersionName = "6.8.1",
            virtualDeviceProfile = null,
            profileDigest = "独立设备档案（首次启动生成）",
            syncStatus = CloneVersionSyncStatus.SYNCED,
            addedPermissions = emptyList(),
            addedForegroundServiceTypes = 0,
            cloneVersionCode = 1L,
            lastUpdateTimeMs = 1_760_111_333_444L,
            installedCapabilities = CloneManifestCapabilities(
                requestedPermissions = emptyList(),
                foregroundServiceTypes = 0,
            ),
        )
        val missingSourceClone = InstalledCloneInfo(
            sourcePackageName = "com.alpha.removed",
            sourceDisplayName = "Alpha",
            clonePackageName = "com.infinitecloner.clone.com_alpha_aabbccdd.s1",
            displayName = "Alpha #1",
            slotNumber = 1,
            remark = null,
            seedVersion = 1,
            builtForSourceVersionCode = 50L,
            currentSourceVersionCode = null,
            currentSourceVersionName = null,
            virtualDeviceProfile = profile,
            profileDigest = "ID:123456 · OAID:OAID-001",
            syncStatus = CloneVersionSyncStatus.SOURCE_MISSING,
            addedPermissions = emptyList(),
            addedForegroundServiceTypes = 0,
            cloneVersionCode = 2L,
            lastUpdateTimeMs = 1_760_111_444_555L,
        )

        val viaGroup = InstalledCloneGroup(
            sourcePackageName = "mark.via",
            sourceDisplayName = "Via",
            sourceVersionName = "6.8.1",
            sourceVersionCode = 105L,
            isSourceInstalled = true,
            clones = listOf(clone1, clone2),
            needsOverlayUpgrade = true,
            hasVersionUpdate = true,
            pendingUpgradeCount = 1,
            sourceLastUpdateTimeMs = 1_760_100_000_000L,
        )
        val alphaGroup = InstalledCloneGroup(
            sourcePackageName = "com.alpha.removed",
            sourceDisplayName = "Alpha",
            sourceVersionName = null,
            sourceVersionCode = null,
            isSourceInstalled = false,
            clones = listOf(missingSourceClone),
            needsOverlayUpgrade = false,
            hasVersionUpdate = false,
            pendingUpgradeCount = 0,
            sourceLastUpdateTimeMs = null,
        )

        val legacySource = SourceAppCatalogItem(
            packageName = "com.example.legacy32",
            displayName = "Legacy32",
            versionName = "1.0.0",
            versionCode = 10L,
            abiCompatibility = AbiCompatibility.INCOMPATIBLE_32BIT_ONLY,
            incompatibilityReason = "仅含 32 位原生库",
            canCreateClone = false,
            splitApkCount = 0,
            installedCloneCount = 0,
            lastUpdateTimeMs = 1_760_050_000_000L,
        )
        val viaSource = SourceAppCatalogItem(
            packageName = "mark.via",
            displayName = "Via",
            versionName = "6.8.1",
            versionCode = 105L,
            abiCompatibility = AbiCompatibility.COMPATIBLE,
            incompatibilityReason = null,
            canCreateClone = true,
            splitApkCount = 2,
            installedCloneCount = 2,
            lastUpdateTimeMs = 1_760_100_000_000L,
        )

        val expectedSnapshot = ManagerWorkspaceSnapshot(
            signingCertificateSha256 = "0123456789abcdef".repeat(4),
            cloneGroups = listOf(viaGroup, alphaGroup),
            sourceApps = listOf(legacySource, viaSource),
        )

        val encoded = WorkspaceCacheRecordCodec.encodeSnapshot(expectedSnapshot, updatedAtMs = 99_999L)
        // Simulate unordered DB cursor rows to verify deterministic restoration ordering
        val unordered = encoded.copy(
            sourceApps = encoded.sourceApps.reversed(),
            cloneGroups = encoded.cloneGroups.reversed(),
            cloneInstances = encoded.cloneInstances.reversed(),
        )
        val decoded = WorkspaceCacheRecordCodec.decodeSnapshot(unordered)

        assertEquals(expectedSnapshot, decoded)
    }

    @Test
    fun returnsNullOnEmptyTablesAndPreservesValidEmptySnapshotWithMeta() {
        val emptyTables = WorkspaceCacheRows(
            meta = null,
            sourceApps = emptyList(),
            cloneGroups = emptyList(),
            cloneInstances = emptyList(),
        )
        assertNull(WorkspaceCacheRecordCodec.decodeSnapshot(emptyTables))

        val emptySnapshot = ManagerWorkspaceSnapshot(
            signingCertificateSha256 = "abcd".repeat(16),
            cloneGroups = emptyList(),
            sourceApps = emptyList(),
        )
        val encoded = WorkspaceCacheRecordCodec.encodeSnapshot(emptySnapshot, updatedAtMs = 1_000L)
        assertEquals(emptySnapshot, WorkspaceCacheRecordCodec.decodeSnapshot(encoded))
    }

    @Test
    fun rejectsCorruptedOrIncompleteRowsSoStoreCanRebuildCleanly() {
        val valid = WorkspaceCacheRecordCodec.encodeSnapshot(
            ManagerWorkspaceSnapshot(
                signingCertificateSha256 = "abcd".repeat(16),
                cloneGroups = listOf(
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
                                clonePackageName = "com.infinitecloner.clone.mark_via_11223344.s1",
                                displayName = "Via #1",
                                slotNumber = 1,
                                remark = null,
                                seedVersion = 1,
                                builtForSourceVersionCode = 100L,
                                currentSourceVersionCode = 100L,
                                currentSourceVersionName = "6.8.0",
                                virtualDeviceProfile = null,
                                profileDigest = "独立设备档案（首次启动生成）",
                                syncStatus = CloneVersionSyncStatus.SYNCED,
                            ),
                        ),
                        needsOverlayUpgrade = false,
                        hasVersionUpdate = false,
                        pendingUpgradeCount = 0,
                    ),
                ),
                sourceApps = listOf(
                    SourceAppCatalogItem(
                        packageName = "mark.via",
                        displayName = "Via",
                        versionName = "6.8.0",
                        versionCode = 100L,
                        abiCompatibility = AbiCompatibility.COMPATIBLE,
                    ),
                ),
            ),
            updatedAtMs = 5_000L,
        )

        // Missing meta while data rows exist
        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceCacheRecordCodec.decodeSnapshot(valid.copy(meta = null))
        }

        // Blank signing fingerprint
        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceCacheRecordCodec.decodeSnapshot(
                valid.copy(meta = valid.meta!!.copy(signingCertificateSha256 = " ")),
            )
        }

        // Corrupted enum value
        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceCacheRecordCodec.decodeSnapshot(
                valid.copy(
                    sourceApps = listOf(valid.sourceApps.single().copy(abiCompatibility = "CORRUPTED_ABI")),
                ),
            )
        }

        // Corrupted permissions JSON
        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceCacheRecordCodec.decodeSnapshot(
                valid.copy(
                    cloneInstances = listOf(
                        valid.cloneInstances.single().copy(addedPermissionsJson = "{not-a-json-array"),
                    ),
                ),
            )
        }

        // Partial virtual device profile fields
        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceCacheRecordCodec.decodeSnapshot(
                valid.copy(
                    cloneInstances = listOf(
                        valid.cloneInstances.single().copy(virtualAndroidId = "only-one-field"),
                    ),
                ),
            )
        }

        // Orphan clone instance without matching group
        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceCacheRecordCodec.decodeSnapshot(
                valid.copy(cloneGroups = emptyList()),
            )
        }

        // Empty clone group without any clone instance
        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceCacheRecordCodec.decodeSnapshot(
                valid.copy(cloneInstances = emptyList()),
            )
        }

        // Corrupted installedPermissions JSON or partially populated clone capabilities
        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceCacheRecordCodec.decodeSnapshot(
                valid.copy(
                    cloneInstances = listOf(
                        valid.cloneInstances.single().copy(
                            installedPermissionsJson = "[]",
                            installedForegroundServiceTypes = null,
                        ),
                    ),
                ),
            )
        }
    }

    @Test
    fun encodesDeltaRowsPreservingUpdatedSourcesGroupsAndRemovals() {
        val updatedSource = SourceAppCatalogItem(
            packageName = "mark.via",
            displayName = "Via",
            versionName = "6.9.0",
            versionCode = 106L,
            abiCompatibility = AbiCompatibility.COMPATIBLE,
            installedCloneCount = 1,
            lastUpdateTimeMs = 1_760_200_000_000L,
        )
        val updatedClone = InstalledCloneInfo(
            sourcePackageName = "mark.via",
            sourceDisplayName = "Via",
            clonePackageName = "com.infinitecloner.clone.mark_via_11223344.s1",
            displayName = "Via #1",
            slotNumber = 1,
            remark = null,
            seedVersion = 1,
            builtForSourceVersionCode = 100L,
            currentSourceVersionCode = 106L,
            currentSourceVersionName = "6.9.0",
            virtualDeviceProfile = null,
            profileDigest = "独立设备档案",
            syncStatus = CloneVersionSyncStatus.AUTO_HOT_SYNCED,
            cloneVersionCode = 1L,
            lastUpdateTimeMs = 1_760_111_222_333L,
            installedCapabilities = CloneManifestCapabilities(
                requestedPermissions = listOf("android.permission.INTERNET"),
                foregroundServiceTypes = 0,
            ),
        )
        val updatedGroup = InstalledCloneGroup(
            sourcePackageName = "mark.via",
            sourceDisplayName = "Via",
            sourceVersionName = "6.9.0",
            sourceVersionCode = 106L,
            isSourceInstalled = true,
            clones = listOf(updatedClone),
            needsOverlayUpgrade = false,
            hasVersionUpdate = true,
            pendingUpgradeCount = 0,
            sourceLastUpdateTimeMs = 1_760_200_000_000L,
        )
        val delta = WorkspaceCacheDelta(
            signingCertificateSha256 = "abcd".repeat(16),
            upsertedSourceApps = listOf(updatedSource),
            removedSourcePackages = setOf("com.removed.app"),
            upsertedCloneGroups = listOf(updatedGroup),
            removedCloneGroupPackages = setOf("com.removed.group"),
            removedClonePackages = setOf("com.infinitecloner.clone.removed.s1"),
        )

        val encoded = WorkspaceCacheRecordCodec.encodeDelta(delta, updatedAtMs = 88_888L)
        assertEquals(88_888L, encoded.updatedAtMs)
        assertEquals(listOf("mark.via"), encoded.upsertedSourceApps.map { it.packageName })
        assertEquals(listOf("mark.via"), encoded.upsertedCloneGroups.map { it.sourcePackageName })
        assertEquals(1, encoded.upsertedCloneInstances.size)
        assertEquals("[\"android.permission.INTERNET\"]", encoded.upsertedCloneInstances.single().installedPermissionsJson)
        assertEquals(0, encoded.upsertedCloneInstances.single().installedForegroundServiceTypes)
        assertEquals(setOf("com.removed.app"), encoded.removedSourcePackages)
        assertEquals(setOf("com.removed.group"), encoded.removedCloneGroupPackages)
        assertEquals(setOf("com.infinitecloner.clone.removed.s1"), encoded.removedClonePackages)
    }
}
