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

internal data class CachedWorkspaceMetaRow(
    val signingCertificateSha256: String,
    val updatedAtMs: Long,
)

internal data class CachedSourceAppRow(
    val packageName: String,
    val displayName: String,
    val versionName: String,
    val versionCode: Long,
    val lastUpdateTimeMs: Long,
    val abiCompatibility: String,
    val incompatibilityReason: String?,
    val splitApkCount: Int,
    val installedCloneCount: Int,
)

internal data class CachedCloneGroupRow(
    val sourcePackageName: String,
    val sourceDisplayName: String,
    val sourceVersionName: String?,
    val sourceVersionCode: Long?,
    val sourceLastUpdateTimeMs: Long?,
    val isSourceInstalled: Boolean,
    val needsOverlayUpgrade: Boolean,
    val hasVersionUpdate: Boolean,
    val pendingUpgradeCount: Int,
)

internal data class CachedCloneInstanceRow(
    val clonePackageName: String,
    val sourcePackageName: String,
    val sourceDisplayName: String,
    val displayName: String,
    val slotNumber: Int,
    val remark: String?,
    val seedVersion: Int,
    val builtForSourceVersionCode: Long,
    val currentSourceVersionCode: Long?,
    val currentSourceVersionName: String?,
    val cloneVersionCode: Long,
    val lastUpdateTimeMs: Long,
    val virtualAndroidId: String?,
    val virtualOaid: String?,
    val virtualVaid: String?,
    val virtualAaid: String?,
    val virtualHardwareSerial: String?,
    val profileDigest: String,
    val syncStatus: String,
    val addedPermissionsJson: String,
    val addedForegroundServiceTypes: Int,
    val installedPermissionsJson: String? = null,
    val installedForegroundServiceTypes: Int? = null,
)

internal data class WorkspaceCacheRows(
    val meta: CachedWorkspaceMetaRow?,
    val sourceApps: List<CachedSourceAppRow>,
    val cloneGroups: List<CachedCloneGroupRow>,
    val cloneInstances: List<CachedCloneInstanceRow>,
)

internal data class WorkspaceCacheDeltaRows(
    val signingCertificateSha256: String,
    val updatedAtMs: Long,
    val upsertedSourceApps: List<CachedSourceAppRow>,
    val removedSourcePackages: Set<String>,
    val upsertedCloneGroups: List<CachedCloneGroupRow>,
    val upsertedCloneInstances: List<CachedCloneInstanceRow>,
    val removedCloneGroupPackages: Set<String>,
    val removedClonePackages: Set<String>,
)

internal object WorkspaceCacheSchema {
    const val DATABASE_NAME = "workspace_cache.db"
    const val DATABASE_VERSION = 2

    const val TABLE_META = "workspace_meta"
    const val TABLE_SOURCE_APPS = "cached_source_apps"
    const val TABLE_CLONE_GROUPS = "cached_clone_groups"
    const val TABLE_CLONE_INSTANCES = "cached_clone_instances"

    const val META_COL_ID = "id"
    const val META_COL_SIGNING_CERT_SHA256 = "signing_cert_sha256"
    const val META_COL_UPDATED_AT_MS = "updated_at_ms"

    const val SOURCE_COL_PACKAGE_NAME = "package_name"
    const val SOURCE_COL_DISPLAY_NAME = "display_name"
    const val SOURCE_COL_VERSION_NAME = "version_name"
    const val SOURCE_COL_VERSION_CODE = "version_code"
    const val SOURCE_COL_LAST_UPDATE_TIME_MS = "last_update_time_ms"
    const val SOURCE_COL_ABI_COMPATIBILITY = "abi_compatibility"
    const val SOURCE_COL_INCOMPATIBILITY_REASON = "incompatibility_reason"
    const val SOURCE_COL_SPLIT_APK_COUNT = "split_apk_count"
    const val SOURCE_COL_INSTALLED_CLONE_COUNT = "installed_clone_count"

    const val GROUP_COL_SOURCE_PACKAGE_NAME = "source_package_name"
    const val GROUP_COL_SOURCE_DISPLAY_NAME = "source_display_name"
    const val GROUP_COL_SOURCE_VERSION_NAME = "source_version_name"
    const val GROUP_COL_SOURCE_VERSION_CODE = "source_version_code"
    const val GROUP_COL_SOURCE_LAST_UPDATE_TIME_MS = "source_last_update_time_ms"
    const val GROUP_COL_IS_SOURCE_INSTALLED = "is_source_installed"
    const val GROUP_COL_NEEDS_OVERLAY_UPGRADE = "needs_overlay_upgrade"
    const val GROUP_COL_HAS_VERSION_UPDATE = "has_version_update"
    const val GROUP_COL_PENDING_UPGRADE_COUNT = "pending_upgrade_count"

    const val CLONE_COL_PACKAGE_NAME = "clone_package_name"
    const val CLONE_COL_SOURCE_PACKAGE_NAME = "source_package_name"
    const val CLONE_COL_SOURCE_DISPLAY_NAME = "source_display_name"
    const val CLONE_COL_DISPLAY_NAME = "display_name"
    const val CLONE_COL_SLOT_NUMBER = "slot_number"
    const val CLONE_COL_REMARK = "remark"
    const val CLONE_COL_SEED_VERSION = "seed_version"
    const val CLONE_COL_BUILT_SOURCE_VERSION_CODE = "built_for_source_version_code"
    const val CLONE_COL_CURRENT_SOURCE_VERSION_CODE = "current_source_version_code"
    const val CLONE_COL_CURRENT_SOURCE_VERSION_NAME = "current_source_version_name"
    const val CLONE_COL_VERSION_CODE = "clone_version_code"
    const val CLONE_COL_LAST_UPDATE_TIME_MS = "last_update_time_ms"
    const val CLONE_COL_VIRTUAL_ANDROID_ID = "virtual_android_id"
    const val CLONE_COL_VIRTUAL_OAID = "virtual_oaid"
    const val CLONE_COL_VIRTUAL_VAID = "virtual_vaid"
    const val CLONE_COL_VIRTUAL_AAID = "virtual_aaid"
    const val CLONE_COL_VIRTUAL_HARDWARE_SERIAL = "virtual_hardware_serial"
    const val CLONE_COL_PROFILE_DIGEST = "profile_digest"
    const val CLONE_COL_SYNC_STATUS = "sync_status"
    const val CLONE_COL_ADDED_PERMISSIONS = "added_permissions"
    const val CLONE_COL_ADDED_FGS_TYPES = "added_foreground_service_types"
    const val CLONE_COL_INSTALLED_PERMISSIONS = "installed_permissions"
    const val CLONE_COL_INSTALLED_FGS_TYPES = "installed_foreground_service_types"

    val TABLES_IN_DELETE_ORDER = listOf(
        TABLE_CLONE_INSTANCES,
        TABLE_CLONE_GROUPS,
        TABLE_SOURCE_APPS,
        TABLE_META,
    )

    val CREATE_STATEMENTS = listOf(
        """
        CREATE TABLE IF NOT EXISTS $TABLE_META (
            $META_COL_ID INTEGER PRIMARY KEY CHECK ($META_COL_ID = 1),
            $META_COL_SIGNING_CERT_SHA256 TEXT NOT NULL,
            $META_COL_UPDATED_AT_MS INTEGER NOT NULL
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS $TABLE_SOURCE_APPS (
            $SOURCE_COL_PACKAGE_NAME TEXT PRIMARY KEY,
            $SOURCE_COL_DISPLAY_NAME TEXT NOT NULL,
            $SOURCE_COL_VERSION_NAME TEXT NOT NULL,
            $SOURCE_COL_VERSION_CODE INTEGER NOT NULL,
            $SOURCE_COL_LAST_UPDATE_TIME_MS INTEGER NOT NULL,
            $SOURCE_COL_ABI_COMPATIBILITY TEXT NOT NULL,
            $SOURCE_COL_INCOMPATIBILITY_REASON TEXT,
            $SOURCE_COL_SPLIT_APK_COUNT INTEGER NOT NULL,
            $SOURCE_COL_INSTALLED_CLONE_COUNT INTEGER NOT NULL
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS $TABLE_CLONE_GROUPS (
            $GROUP_COL_SOURCE_PACKAGE_NAME TEXT PRIMARY KEY,
            $GROUP_COL_SOURCE_DISPLAY_NAME TEXT NOT NULL,
            $GROUP_COL_SOURCE_VERSION_NAME TEXT,
            $GROUP_COL_SOURCE_VERSION_CODE INTEGER,
            $GROUP_COL_SOURCE_LAST_UPDATE_TIME_MS INTEGER,
            $GROUP_COL_IS_SOURCE_INSTALLED INTEGER NOT NULL,
            $GROUP_COL_NEEDS_OVERLAY_UPGRADE INTEGER NOT NULL,
            $GROUP_COL_HAS_VERSION_UPDATE INTEGER NOT NULL,
            $GROUP_COL_PENDING_UPGRADE_COUNT INTEGER NOT NULL
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS $TABLE_CLONE_INSTANCES (
            $CLONE_COL_PACKAGE_NAME TEXT PRIMARY KEY,
            $CLONE_COL_SOURCE_PACKAGE_NAME TEXT NOT NULL,
            $CLONE_COL_SOURCE_DISPLAY_NAME TEXT NOT NULL,
            $CLONE_COL_DISPLAY_NAME TEXT NOT NULL,
            $CLONE_COL_SLOT_NUMBER INTEGER NOT NULL,
            $CLONE_COL_REMARK TEXT,
            $CLONE_COL_SEED_VERSION INTEGER NOT NULL,
            $CLONE_COL_BUILT_SOURCE_VERSION_CODE INTEGER NOT NULL,
            $CLONE_COL_CURRENT_SOURCE_VERSION_CODE INTEGER,
            $CLONE_COL_CURRENT_SOURCE_VERSION_NAME TEXT,
            $CLONE_COL_VERSION_CODE INTEGER NOT NULL,
            $CLONE_COL_LAST_UPDATE_TIME_MS INTEGER NOT NULL,
            $CLONE_COL_VIRTUAL_ANDROID_ID TEXT,
            $CLONE_COL_VIRTUAL_OAID TEXT,
            $CLONE_COL_VIRTUAL_VAID TEXT,
            $CLONE_COL_VIRTUAL_AAID TEXT,
            $CLONE_COL_VIRTUAL_HARDWARE_SERIAL TEXT,
            $CLONE_COL_PROFILE_DIGEST TEXT NOT NULL,
            $CLONE_COL_SYNC_STATUS TEXT NOT NULL,
            $CLONE_COL_ADDED_PERMISSIONS TEXT NOT NULL,
            $CLONE_COL_ADDED_FGS_TYPES INTEGER NOT NULL,
            $CLONE_COL_INSTALLED_PERMISSIONS TEXT,
            $CLONE_COL_INSTALLED_FGS_TYPES INTEGER
        )
        """.trimIndent(),
        """
        CREATE INDEX IF NOT EXISTS idx_cached_clone_instances_source_pkg
            ON $TABLE_CLONE_INSTANCES($CLONE_COL_SOURCE_PACKAGE_NAME)
        """.trimIndent(),
    )
}

/**
 * Maps between domain workspace snapshots and normalized SQLite row records while enforcing structural integrity.
 */
internal object WorkspaceCacheRecordCodec {

    fun encodeSnapshot(
        snapshot: ManagerWorkspaceSnapshot,
        updatedAtMs: Long,
    ): WorkspaceCacheRows {
        require(snapshot.signingCertificateSha256.isNotBlank()) {
            "signingCertificateSha256 must not be blank"
        }
        val meta = CachedWorkspaceMetaRow(
            signingCertificateSha256 = snapshot.signingCertificateSha256,
            updatedAtMs = updatedAtMs,
        )
        val sourceRows = snapshot.sourceApps.map(::encodeSourceAppRow)
        val groupRows = snapshot.cloneGroups.map(::encodeCloneGroupRow)
        val cloneRows = snapshot.cloneGroups.flatMap { group ->
            group.clones.map(::encodeCloneInstanceRow)
        }
        return WorkspaceCacheRows(
            meta = meta,
            sourceApps = sourceRows,
            cloneGroups = groupRows,
            cloneInstances = cloneRows,
        )
    }

    fun encodeDelta(
        delta: WorkspaceCacheDelta,
        updatedAtMs: Long,
    ): WorkspaceCacheDeltaRows {
        require(delta.signingCertificateSha256.isNotBlank()) {
            "signingCertificateSha256 must not be blank"
        }
        return WorkspaceCacheDeltaRows(
            signingCertificateSha256 = delta.signingCertificateSha256,
            updatedAtMs = updatedAtMs,
            upsertedSourceApps = delta.upsertedSourceApps.map(::encodeSourceAppRow),
            removedSourcePackages = delta.removedSourcePackages,
            upsertedCloneGroups = delta.upsertedCloneGroups.map(::encodeCloneGroupRow),
            upsertedCloneInstances = delta.upsertedCloneGroups.flatMap { group ->
                group.clones.map(::encodeCloneInstanceRow)
            },
            removedCloneGroupPackages = delta.removedCloneGroupPackages,
            removedClonePackages = delta.removedClonePackages,
        )
    }

    private fun encodeSourceAppRow(item: SourceAppCatalogItem): CachedSourceAppRow =
        CachedSourceAppRow(
            packageName = item.packageName,
            displayName = item.displayName,
            versionName = item.versionName,
            versionCode = item.versionCode,
            lastUpdateTimeMs = item.lastUpdateTimeMs,
            abiCompatibility = item.abiCompatibility.name,
            incompatibilityReason = item.incompatibilityReason,
            splitApkCount = item.splitApkCount,
            installedCloneCount = item.installedCloneCount,
        )

    private fun encodeCloneGroupRow(group: InstalledCloneGroup): CachedCloneGroupRow =
        CachedCloneGroupRow(
            sourcePackageName = group.sourcePackageName,
            sourceDisplayName = group.sourceDisplayName,
            sourceVersionName = group.sourceVersionName,
            sourceVersionCode = group.sourceVersionCode,
            sourceLastUpdateTimeMs = group.sourceLastUpdateTimeMs,
            isSourceInstalled = group.isSourceInstalled,
            needsOverlayUpgrade = group.needsOverlayUpgrade,
            hasVersionUpdate = group.hasVersionUpdate,
            pendingUpgradeCount = group.pendingUpgradeCount,
        )

    private fun encodeCloneInstanceRow(clone: InstalledCloneInfo): CachedCloneInstanceRow =
        CachedCloneInstanceRow(
            clonePackageName = clone.clonePackageName,
            sourcePackageName = clone.sourcePackageName,
            sourceDisplayName = clone.sourceDisplayName,
            displayName = clone.displayName,
            slotNumber = clone.slotNumber,
            remark = clone.remark,
            seedVersion = clone.seedVersion,
            builtForSourceVersionCode = clone.builtForSourceVersionCode,
            currentSourceVersionCode = clone.currentSourceVersionCode,
            currentSourceVersionName = clone.currentSourceVersionName,
            cloneVersionCode = clone.cloneVersionCode,
            lastUpdateTimeMs = clone.lastUpdateTimeMs,
            virtualAndroidId = clone.virtualDeviceProfile?.androidId,
            virtualOaid = clone.virtualDeviceProfile?.oaid,
            virtualVaid = clone.virtualDeviceProfile?.vaid,
            virtualAaid = clone.virtualDeviceProfile?.aaid,
            virtualHardwareSerial = clone.virtualDeviceProfile?.hardwareSerial,
            profileDigest = clone.profileDigest,
            syncStatus = clone.syncStatus.name,
            addedPermissionsJson = encodePermissionsJson(clone.addedPermissions),
            addedForegroundServiceTypes = clone.addedForegroundServiceTypes,
            installedPermissionsJson = clone.installedCapabilities?.let { encodePermissionsJson(it.requestedPermissions) },
            installedForegroundServiceTypes = clone.installedCapabilities?.foregroundServiceTypes,
        )

    fun decodeSnapshot(rows: WorkspaceCacheRows): ManagerWorkspaceSnapshot? {
        val meta = rows.meta
        if (meta == null) {
            if (rows.sourceApps.isEmpty() && rows.cloneGroups.isEmpty() && rows.cloneInstances.isEmpty()) {
                return null
            }
            throw IllegalArgumentException("Workspace cache missing workspace_meta row")
        }
        require(meta.signingCertificateSha256.isNotBlank()) {
            "Workspace cache has blank signingCertificateSha256"
        }

        val seenSourcePkgs = HashSet<String>(rows.sourceApps.size)
        val sourceApps = rows.sourceApps
            .map { row ->
                require(row.packageName.isNotBlank()) { "Cached source app has blank packageName" }
                require(seenSourcePkgs.add(row.packageName)) {
                    "Duplicate cached source packageName: ${row.packageName}"
                }
                val abi = AbiCompatibility.valueOf(row.abiCompatibility)
                SourceAppCatalogItem(
                    packageName = row.packageName,
                    displayName = row.displayName,
                    versionName = row.versionName,
                    versionCode = row.versionCode,
                    abiCompatibility = abi,
                    incompatibilityReason = row.incompatibilityReason,
                    canCreateClone = abi == AbiCompatibility.COMPATIBLE,
                    splitApkCount = row.splitApkCount,
                    installedCloneCount = row.installedCloneCount,
                    lastUpdateTimeMs = row.lastUpdateTimeMs,
                )
            }
            .sortedBy { it.displayName.lowercase() }

        val groupPackages = HashSet<String>(rows.cloneGroups.size)
        for (group in rows.cloneGroups) {
            require(group.sourcePackageName.isNotBlank()) { "Cached clone group has blank sourcePackageName" }
            require(groupPackages.add(group.sourcePackageName)) {
                "Duplicate cached clone group: ${group.sourcePackageName}"
            }
        }

        val seenClonePkgs = HashSet<String>(rows.cloneInstances.size)
        val clonesBySource = LinkedHashMap<String, MutableList<InstalledCloneInfo>>()
        for (row in rows.cloneInstances) {
            require(row.clonePackageName.isNotBlank()) { "Cached clone instance has blank clonePackageName" }
            require(seenClonePkgs.add(row.clonePackageName)) {
                "Duplicate cached clone instance: ${row.clonePackageName}"
            }
            require(row.sourcePackageName in groupPackages) {
                "Orphan cached clone instance ${row.clonePackageName} references missing group ${row.sourcePackageName}"
            }
            val syncStatus = CloneVersionSyncStatus.valueOf(row.syncStatus)
            val profile = decodeVirtualDeviceProfile(row)
            val addedPermissions = decodePermissionsJson(row.addedPermissionsJson)
            require((row.installedPermissionsJson == null) == (row.installedForegroundServiceTypes == null)) {
                "Partially populated clone capabilities in cached clone ${row.clonePackageName}"
            }
            val installedCapabilities = row.installedPermissionsJson?.let { permsJson ->
                CloneManifestCapabilities(
                    requestedPermissions = decodePermissionsJson(permsJson),
                    foregroundServiceTypes = row.installedForegroundServiceTypes!!,
                )
            }

            val info = InstalledCloneInfo(
                sourcePackageName = row.sourcePackageName,
                sourceDisplayName = row.sourceDisplayName,
                clonePackageName = row.clonePackageName,
                displayName = row.displayName,
                slotNumber = row.slotNumber,
                remark = row.remark,
                seedVersion = row.seedVersion,
                builtForSourceVersionCode = row.builtForSourceVersionCode,
                currentSourceVersionCode = row.currentSourceVersionCode,
                currentSourceVersionName = row.currentSourceVersionName,
                virtualDeviceProfile = profile,
                profileDigest = row.profileDigest,
                syncStatus = syncStatus,
                addedPermissions = addedPermissions,
                addedForegroundServiceTypes = row.addedForegroundServiceTypes,
                cloneVersionCode = row.cloneVersionCode,
                lastUpdateTimeMs = row.lastUpdateTimeMs,
                installedCapabilities = installedCapabilities,
            )
            clonesBySource.getOrPut(row.sourcePackageName) { mutableListOf() }.add(info)
        }

        val cloneGroups = rows.cloneGroups
            .map { groupRow ->
                val clones = clonesBySource[groupRow.sourcePackageName]
                    ?.sortedBy { it.slotNumber }
                    ?: throw IllegalArgumentException(
                        "Cached clone group ${groupRow.sourcePackageName} has no clone instances",
                    )
                InstalledCloneGroup(
                    sourcePackageName = groupRow.sourcePackageName,
                    sourceDisplayName = groupRow.sourceDisplayName,
                    sourceVersionName = groupRow.sourceVersionName,
                    sourceVersionCode = groupRow.sourceVersionCode,
                    isSourceInstalled = groupRow.isSourceInstalled,
                    clones = clones,
                    needsOverlayUpgrade = groupRow.needsOverlayUpgrade,
                    hasVersionUpdate = groupRow.hasVersionUpdate,
                    pendingUpgradeCount = groupRow.pendingUpgradeCount,
                    sourceLastUpdateTimeMs = groupRow.sourceLastUpdateTimeMs,
                )
            }
            .sortedWith(
                compareByDescending<InstalledCloneGroup> { it.needsOverlayUpgrade }
                    .thenBy { it.sourceDisplayName.lowercase() },
            )

        return ManagerWorkspaceSnapshot(
            signingCertificateSha256 = meta.signingCertificateSha256,
            cloneGroups = cloneGroups,
            sourceApps = sourceApps,
        )
    }

    private fun decodeVirtualDeviceProfile(row: CachedCloneInstanceRow): VirtualDeviceProfile? {
        val fields = listOf(
            row.virtualAndroidId,
            row.virtualOaid,
            row.virtualVaid,
            row.virtualAaid,
            row.virtualHardwareSerial,
        )
        if (fields.all { it == null }) {
            return null
        }
        require(fields.all { !it.isNullOrBlank() }) {
            "Partially populated VirtualDeviceProfile in cached clone ${row.clonePackageName}"
        }
        return VirtualDeviceProfile(
            androidId = row.virtualAndroidId!!,
            oaid = row.virtualOaid!!,
            vaid = row.virtualVaid!!,
            aaid = row.virtualAaid!!,
            hardwareSerial = row.virtualHardwareSerial!!,
        )
    }

    fun encodePermissionsJson(permissions: List<String>): String = buildString {
        append('[')
        permissions.forEachIndexed { index, value ->
            if (index > 0) append(',')
            append('"')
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
            append('"')
        }
        append(']')
    }

    fun decodePermissionsJson(raw: String): List<String> {
        val trimmed = raw.trim()
        require(trimmed.startsWith('[') && trimmed.endsWith(']')) {
            "Expected JSON array for addedPermissions, got: $raw"
        }
        val items = mutableListOf<String>()
        var i = 1
        val end = trimmed.length - 1
        fun skipWs() {
            while (i < end && trimmed[i].isWhitespace()) i++
        }
        skipWs()
        if (i == end) return emptyList()
        while (i < end) {
            skipWs()
            require(i < end && trimmed[i] == '"') { "Expected string literal at index $i" }
            i++
            val sb = StringBuilder()
            var closed = false
            while (i < end) {
                val ch = trimmed[i++]
                when (ch) {
                    '"' -> {
                        closed = true
                        break
                    }
                    '\\' -> {
                        require(i < end) { "Unterminated escape in permissions JSON" }
                        when (val esc = trimmed[i++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                require(i + 4 <= end) { "Invalid unicode escape in permissions JSON" }
                                sb.append(trimmed.substring(i, i + 4).toInt(16).toChar())
                                i += 4
                            }
                            else -> sb.append(esc)
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            require(closed) { "Unterminated string in permissions JSON" }
            items += sb.toString()
            skipWs()
            if (i < end) {
                require(trimmed[i] == ',') { "Expected ',' at index $i" }
                i++
                skipWs()
                require(i < end) { "Trailing comma in permissions JSON" }
            }
        }
        return items
    }
}
