package com.infinitecloner.manager

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.DefaultDatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import com.infinitecloner.core.clone.ManagerWorkspaceSnapshot
import com.infinitecloner.core.clone.WorkspaceCacheDelta
import com.infinitecloner.core.clone.WorkspaceSnapshotCache

/**
 * Thread-safe SQLite persistence for [ManagerWorkspaceSnapshot] with atomic full-snapshot
 * transactions and automatic rebuild fallback on schema change or database corruption.
 */
internal class SqliteWorkspaceCacheStore(
    context: Context,
    private val databaseName: String = WorkspaceCacheSchema.DATABASE_NAME,
) : WorkspaceSnapshotCache {

    private val appContext: Context = context.applicationContext ?: context
    private val dbLock = Any()
    private var openHelper: CacheOpenHelper? = null

    override fun readSnapshot(): ManagerWorkspaceSnapshot? = synchronized(dbLock) {
        try {
            val db = getHelperLocked().readableDatabase
            val rows = readRowsLocked(db)
            WorkspaceCacheRecordCodec.decodeSnapshot(rows)
        } catch (err: Exception) {
            Log.w(TAG, "Workspace cache read failed; resetting SQLite cache", err)
            resetDatabaseLocked()
            null
        }
    }

    override fun replaceSnapshot(snapshot: ManagerWorkspaceSnapshot) {
        synchronized(dbLock) {
            val rows = WorkspaceCacheRecordCodec.encodeSnapshot(
                snapshot = snapshot,
                updatedAtMs = System.currentTimeMillis(),
            )
            executeWriteWithResetRetry { db ->
                writeRowsTransactionallyLocked(db, rows)
            }
        }
    }

    override fun applyDelta(
        delta: WorkspaceCacheDelta,
        fallbackSnapshot: ManagerWorkspaceSnapshot,
    ) {
        synchronized(dbLock) {
            val nowMs = System.currentTimeMillis()
            val encodedDelta = WorkspaceCacheRecordCodec.encodeDelta(delta, updatedAtMs = nowMs)
            executeWriteWithResetRetry(
                onResetRetry = { db ->
                    val fullRows = WorkspaceCacheRecordCodec.encodeSnapshot(fallbackSnapshot, nowMs)
                    writeRowsTransactionallyLocked(db, fullRows)
                },
            ) { db ->
                applyDeltaTransactionallyLocked(db, encodedDelta, fallbackSnapshot, nowMs)
            }
        }
    }

    private inline fun executeWriteWithResetRetry(
        onResetRetry: (SQLiteDatabase) -> Unit = {},
        primaryWrite: (SQLiteDatabase) -> Unit,
    ) {
        try {
            primaryWrite(getHelperLocked().writableDatabase)
        } catch (firstErr: Exception) {
            Log.w(TAG, "Workspace cache write failed; rebuilding SQLite cache and retrying once", firstErr)
            resetDatabaseLocked()
            try {
                onResetRetry(getHelperLocked().writableDatabase)
            } catch (retryErr: Exception) {
                Log.w(TAG, "Workspace cache retry write failed; continuing without cached state", retryErr)
            }
        }
    }

    private fun executeWriteWithResetRetry(
        primaryWrite: (SQLiteDatabase) -> Unit,
    ) {
        try {
            primaryWrite(getHelperLocked().writableDatabase)
        } catch (firstErr: Exception) {
            Log.w(TAG, "Workspace cache write failed; rebuilding SQLite cache and retrying once", firstErr)
            resetDatabaseLocked()
            try {
                primaryWrite(getHelperLocked().writableDatabase)
            } catch (retryErr: Exception) {
                Log.w(TAG, "Workspace cache retry write failed; continuing without cached state", retryErr)
            }
        }
    }

    override fun clear() {
        synchronized(dbLock) {
            try {
                val db = getHelperLocked().writableDatabase
                db.beginTransaction()
                try {
                    clearAllTablesLocked(db)
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            } catch (err: Exception) {
                Log.w(TAG, "Workspace cache clear failed; deleting database file", err)
                resetDatabaseLocked()
            }
        }
    }

    private fun getHelperLocked(): CacheOpenHelper {
        val existing = openHelper
        if (existing != null) return existing
        val created = CacheOpenHelper(appContext, databaseName)
        openHelper = created
        return created
    }

    private fun resetDatabaseLocked() {
        runCatching { openHelper?.close() }
        openHelper = null
        runCatching { appContext.deleteDatabase(databaseName) }
        runCatching {
            val dbFile = appContext.getDatabasePath(databaseName)
            SQLiteDatabase.deleteDatabase(dbFile)
        }
    }

    private fun writeRowsTransactionallyLocked(db: SQLiteDatabase, rows: WorkspaceCacheRows) {
        db.beginTransaction()
        try {
            clearAllTablesLocked(db)

            val meta = requireNotNull(rows.meta) { "Cannot persist null meta row" }
            val metaValues = ContentValues(3).apply {
                put(WorkspaceCacheSchema.META_COL_ID, 1)
                put(WorkspaceCacheSchema.META_COL_SIGNING_CERT_SHA256, meta.signingCertificateSha256)
                put(WorkspaceCacheSchema.META_COL_UPDATED_AT_MS, meta.updatedAtMs)
            }
            db.insertOrThrow(WorkspaceCacheSchema.TABLE_META, null, metaValues)

            for (source in rows.sourceApps) {
                db.insertOrThrow(WorkspaceCacheSchema.TABLE_SOURCE_APPS, null, sourceContentValues(source))
            }

            for (group in rows.cloneGroups) {
                db.insertOrThrow(WorkspaceCacheSchema.TABLE_CLONE_GROUPS, null, groupContentValues(group))
            }

            for (clone in rows.cloneInstances) {
                db.insertOrThrow(WorkspaceCacheSchema.TABLE_CLONE_INSTANCES, null, cloneContentValues(clone))
            }

            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun applyDeltaTransactionallyLocked(
        db: SQLiteDatabase,
        delta: WorkspaceCacheDeltaRows,
        fallbackSnapshot: ManagerWorkspaceSnapshot,
        nowMs: Long,
    ) {
        db.beginTransaction()
        try {
            val existingCert = readTableRows(db, WorkspaceCacheSchema.TABLE_META) { c ->
                c.getString(c.getColumnIndexOrThrow(WorkspaceCacheSchema.META_COL_SIGNING_CERT_SHA256))
            }.singleOrNull()
            if (existingCert != delta.signingCertificateSha256) {
                db.endTransaction()
                val fullRows = WorkspaceCacheRecordCodec.encodeSnapshot(fallbackSnapshot, nowMs)
                writeRowsTransactionallyLocked(db, fullRows)
                return
            }

            val metaValues = ContentValues(1).apply {
                put(WorkspaceCacheSchema.META_COL_UPDATED_AT_MS, delta.updatedAtMs)
            }
            db.update(
                WorkspaceCacheSchema.TABLE_META,
                metaValues,
                "${WorkspaceCacheSchema.META_COL_ID} = ?",
                arrayOf("1"),
            )

            deleteWhereIn(
                db = db,
                table = WorkspaceCacheSchema.TABLE_SOURCE_APPS,
                column = WorkspaceCacheSchema.SOURCE_COL_PACKAGE_NAME,
                values = delta.removedSourcePackages,
            )
            for (source in delta.upsertedSourceApps) {
                db.insertWithOnConflict(
                    WorkspaceCacheSchema.TABLE_SOURCE_APPS,
                    null,
                    sourceContentValues(source),
                    SQLiteDatabase.CONFLICT_REPLACE,
                )
            }

            deleteWhereIn(
                db = db,
                table = WorkspaceCacheSchema.TABLE_CLONE_INSTANCES,
                column = WorkspaceCacheSchema.CLONE_COL_PACKAGE_NAME,
                values = delta.removedClonePackages,
            )
            deleteWhereIn(
                db = db,
                table = WorkspaceCacheSchema.TABLE_CLONE_INSTANCES,
                column = WorkspaceCacheSchema.CLONE_COL_SOURCE_PACKAGE_NAME,
                values = delta.removedCloneGroupPackages,
            )
            deleteWhereIn(
                db = db,
                table = WorkspaceCacheSchema.TABLE_CLONE_GROUPS,
                column = WorkspaceCacheSchema.GROUP_COL_SOURCE_PACKAGE_NAME,
                values = delta.removedCloneGroupPackages,
            )

            val clonesByGroup = delta.upsertedCloneInstances.groupBy { it.sourcePackageName }
            for (group in delta.upsertedCloneGroups) {
                db.insertWithOnConflict(
                    WorkspaceCacheSchema.TABLE_CLONE_GROUPS,
                    null,
                    groupContentValues(group),
                    SQLiteDatabase.CONFLICT_REPLACE,
                )
                db.delete(
                    WorkspaceCacheSchema.TABLE_CLONE_INSTANCES,
                    "${WorkspaceCacheSchema.CLONE_COL_SOURCE_PACKAGE_NAME} = ?",
                    arrayOf(group.sourcePackageName),
                )
                for (clone in clonesByGroup[group.sourcePackageName].orEmpty()) {
                    db.insertWithOnConflict(
                        WorkspaceCacheSchema.TABLE_CLONE_INSTANCES,
                        null,
                        cloneContentValues(clone),
                        SQLiteDatabase.CONFLICT_REPLACE,
                    )
                }
            }

            db.setTransactionSuccessful()
        } finally {
            if (db.inTransaction()) {
                db.endTransaction()
            }
        }
    }

    private fun deleteWhereIn(
        db: SQLiteDatabase,
        table: String,
        column: String,
        values: Collection<String>,
    ) {
        if (values.isEmpty()) return
        for (chunk in values.chunked(SQLITE_IN_CLAUSE_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            db.delete(table, "$column IN ($placeholders)", chunk.toTypedArray())
        }
    }

    private fun sourceContentValues(source: CachedSourceAppRow): ContentValues =
        ContentValues(9).apply {
            put(WorkspaceCacheSchema.SOURCE_COL_PACKAGE_NAME, source.packageName)
            put(WorkspaceCacheSchema.SOURCE_COL_DISPLAY_NAME, source.displayName)
            put(WorkspaceCacheSchema.SOURCE_COL_VERSION_NAME, source.versionName)
            put(WorkspaceCacheSchema.SOURCE_COL_VERSION_CODE, source.versionCode)
            put(WorkspaceCacheSchema.SOURCE_COL_LAST_UPDATE_TIME_MS, source.lastUpdateTimeMs)
            put(WorkspaceCacheSchema.SOURCE_COL_ABI_COMPATIBILITY, source.abiCompatibility)
            put(WorkspaceCacheSchema.SOURCE_COL_INCOMPATIBILITY_REASON, source.incompatibilityReason)
            put(WorkspaceCacheSchema.SOURCE_COL_SPLIT_APK_COUNT, source.splitApkCount)
            put(WorkspaceCacheSchema.SOURCE_COL_INSTALLED_CLONE_COUNT, source.installedCloneCount)
        }

    private fun groupContentValues(group: CachedCloneGroupRow): ContentValues =
        ContentValues(9).apply {
            put(WorkspaceCacheSchema.GROUP_COL_SOURCE_PACKAGE_NAME, group.sourcePackageName)
            put(WorkspaceCacheSchema.GROUP_COL_SOURCE_DISPLAY_NAME, group.sourceDisplayName)
            put(WorkspaceCacheSchema.GROUP_COL_SOURCE_VERSION_NAME, group.sourceVersionName)
            put(WorkspaceCacheSchema.GROUP_COL_SOURCE_VERSION_CODE, group.sourceVersionCode)
            put(WorkspaceCacheSchema.GROUP_COL_SOURCE_LAST_UPDATE_TIME_MS, group.sourceLastUpdateTimeMs)
            put(WorkspaceCacheSchema.GROUP_COL_IS_SOURCE_INSTALLED, if (group.isSourceInstalled) 1 else 0)
            put(WorkspaceCacheSchema.GROUP_COL_NEEDS_OVERLAY_UPGRADE, if (group.needsOverlayUpgrade) 1 else 0)
            put(WorkspaceCacheSchema.GROUP_COL_HAS_VERSION_UPDATE, if (group.hasVersionUpdate) 1 else 0)
            put(WorkspaceCacheSchema.GROUP_COL_PENDING_UPGRADE_COUNT, group.pendingUpgradeCount)
        }

    private fun cloneContentValues(clone: CachedCloneInstanceRow): ContentValues =
        ContentValues(23).apply {
            put(WorkspaceCacheSchema.CLONE_COL_PACKAGE_NAME, clone.clonePackageName)
            put(WorkspaceCacheSchema.CLONE_COL_SOURCE_PACKAGE_NAME, clone.sourcePackageName)
            put(WorkspaceCacheSchema.CLONE_COL_SOURCE_DISPLAY_NAME, clone.sourceDisplayName)
            put(WorkspaceCacheSchema.CLONE_COL_DISPLAY_NAME, clone.displayName)
            put(WorkspaceCacheSchema.CLONE_COL_SLOT_NUMBER, clone.slotNumber)
            put(WorkspaceCacheSchema.CLONE_COL_REMARK, clone.remark)
            put(WorkspaceCacheSchema.CLONE_COL_SEED_VERSION, clone.seedVersion)
            put(WorkspaceCacheSchema.CLONE_COL_BUILT_SOURCE_VERSION_CODE, clone.builtForSourceVersionCode)
            put(WorkspaceCacheSchema.CLONE_COL_CURRENT_SOURCE_VERSION_CODE, clone.currentSourceVersionCode)
            put(WorkspaceCacheSchema.CLONE_COL_CURRENT_SOURCE_VERSION_NAME, clone.currentSourceVersionName)
            put(WorkspaceCacheSchema.CLONE_COL_VERSION_CODE, clone.cloneVersionCode)
            put(WorkspaceCacheSchema.CLONE_COL_LAST_UPDATE_TIME_MS, clone.lastUpdateTimeMs)
            put(WorkspaceCacheSchema.CLONE_COL_VIRTUAL_ANDROID_ID, clone.virtualAndroidId)
            put(WorkspaceCacheSchema.CLONE_COL_VIRTUAL_OAID, clone.virtualOaid)
            put(WorkspaceCacheSchema.CLONE_COL_VIRTUAL_VAID, clone.virtualVaid)
            put(WorkspaceCacheSchema.CLONE_COL_VIRTUAL_AAID, clone.virtualAaid)
            put(WorkspaceCacheSchema.CLONE_COL_VIRTUAL_HARDWARE_SERIAL, clone.virtualHardwareSerial)
            put(WorkspaceCacheSchema.CLONE_COL_PROFILE_DIGEST, clone.profileDigest)
            put(WorkspaceCacheSchema.CLONE_COL_SYNC_STATUS, clone.syncStatus)
            put(WorkspaceCacheSchema.CLONE_COL_ADDED_PERMISSIONS, clone.addedPermissionsJson)
            put(WorkspaceCacheSchema.CLONE_COL_ADDED_FGS_TYPES, clone.addedForegroundServiceTypes)
            put(WorkspaceCacheSchema.CLONE_COL_INSTALLED_PERMISSIONS, clone.installedPermissionsJson)
            put(WorkspaceCacheSchema.CLONE_COL_INSTALLED_FGS_TYPES, clone.installedForegroundServiceTypes)
        }

    private fun clearAllTablesLocked(db: SQLiteDatabase) {
        for (table in WorkspaceCacheSchema.TABLES_IN_DELETE_ORDER) {
            db.delete(table, null, null)
        }
    }

    private fun readRowsLocked(db: SQLiteDatabase): WorkspaceCacheRows {
        val meta = readTableRows(db, WorkspaceCacheSchema.TABLE_META) { c ->
            CachedWorkspaceMetaRow(
                signingCertificateSha256 = c.getString(c.getColumnIndexOrThrow(WorkspaceCacheSchema.META_COL_SIGNING_CERT_SHA256)),
                updatedAtMs = c.getLong(c.getColumnIndexOrThrow(WorkspaceCacheSchema.META_COL_UPDATED_AT_MS)),
            )
        }.singleOrNull()

        val sourceApps = readTableRows(db, WorkspaceCacheSchema.TABLE_SOURCE_APPS) { c ->
            CachedSourceAppRow(
                packageName = c.getString(c.getColumnIndexOrThrow(WorkspaceCacheSchema.SOURCE_COL_PACKAGE_NAME)),
                displayName = c.getString(c.getColumnIndexOrThrow(WorkspaceCacheSchema.SOURCE_COL_DISPLAY_NAME)),
                versionName = c.getString(c.getColumnIndexOrThrow(WorkspaceCacheSchema.SOURCE_COL_VERSION_NAME)),
                versionCode = c.getLong(c.getColumnIndexOrThrow(WorkspaceCacheSchema.SOURCE_COL_VERSION_CODE)),
                lastUpdateTimeMs = c.getLong(c.getColumnIndexOrThrow(WorkspaceCacheSchema.SOURCE_COL_LAST_UPDATE_TIME_MS)),
                abiCompatibility = c.getString(c.getColumnIndexOrThrow(WorkspaceCacheSchema.SOURCE_COL_ABI_COMPATIBILITY)),
                incompatibilityReason = c.getStringOrNull(WorkspaceCacheSchema.SOURCE_COL_INCOMPATIBILITY_REASON),
                splitApkCount = c.getInt(c.getColumnIndexOrThrow(WorkspaceCacheSchema.SOURCE_COL_SPLIT_APK_COUNT)),
                installedCloneCount = c.getInt(c.getColumnIndexOrThrow(WorkspaceCacheSchema.SOURCE_COL_INSTALLED_CLONE_COUNT)),
            )
        }

        val cloneGroups = readTableRows(db, WorkspaceCacheSchema.TABLE_CLONE_GROUPS) { c ->
            CachedCloneGroupRow(
                sourcePackageName = c.getString(c.getColumnIndexOrThrow(WorkspaceCacheSchema.GROUP_COL_SOURCE_PACKAGE_NAME)),
                sourceDisplayName = c.getString(c.getColumnIndexOrThrow(WorkspaceCacheSchema.GROUP_COL_SOURCE_DISPLAY_NAME)),
                sourceVersionName = c.getStringOrNull(WorkspaceCacheSchema.GROUP_COL_SOURCE_VERSION_NAME),
                sourceVersionCode = c.getLongOrNull(WorkspaceCacheSchema.GROUP_COL_SOURCE_VERSION_CODE),
                sourceLastUpdateTimeMs = c.getLongOrNull(WorkspaceCacheSchema.GROUP_COL_SOURCE_LAST_UPDATE_TIME_MS),
                isSourceInstalled = c.getInt(c.getColumnIndexOrThrow(WorkspaceCacheSchema.GROUP_COL_IS_SOURCE_INSTALLED)) != 0,
                needsOverlayUpgrade = c.getInt(c.getColumnIndexOrThrow(WorkspaceCacheSchema.GROUP_COL_NEEDS_OVERLAY_UPGRADE)) != 0,
                hasVersionUpdate = c.getInt(c.getColumnIndexOrThrow(WorkspaceCacheSchema.GROUP_COL_HAS_VERSION_UPDATE)) != 0,
                pendingUpgradeCount = c.getInt(c.getColumnIndexOrThrow(WorkspaceCacheSchema.GROUP_COL_PENDING_UPGRADE_COUNT)),
            )
        }

        val cloneInstances = readTableRows(db, WorkspaceCacheSchema.TABLE_CLONE_INSTANCES) { c ->
            CachedCloneInstanceRow(
                clonePackageName = c.getString(c.getColumnIndexOrThrow(WorkspaceCacheSchema.CLONE_COL_PACKAGE_NAME)),
                sourcePackageName = c.getString(c.getColumnIndexOrThrow(WorkspaceCacheSchema.CLONE_COL_SOURCE_PACKAGE_NAME)),
                sourceDisplayName = c.getString(c.getColumnIndexOrThrow(WorkspaceCacheSchema.CLONE_COL_SOURCE_DISPLAY_NAME)),
                displayName = c.getString(c.getColumnIndexOrThrow(WorkspaceCacheSchema.CLONE_COL_DISPLAY_NAME)),
                slotNumber = c.getInt(c.getColumnIndexOrThrow(WorkspaceCacheSchema.CLONE_COL_SLOT_NUMBER)),
                remark = c.getStringOrNull(WorkspaceCacheSchema.CLONE_COL_REMARK),
                seedVersion = c.getInt(c.getColumnIndexOrThrow(WorkspaceCacheSchema.CLONE_COL_SEED_VERSION)),
                builtForSourceVersionCode = c.getLong(c.getColumnIndexOrThrow(WorkspaceCacheSchema.CLONE_COL_BUILT_SOURCE_VERSION_CODE)),
                currentSourceVersionCode = c.getLongOrNull(WorkspaceCacheSchema.CLONE_COL_CURRENT_SOURCE_VERSION_CODE),
                currentSourceVersionName = c.getStringOrNull(WorkspaceCacheSchema.CLONE_COL_CURRENT_SOURCE_VERSION_NAME),
                cloneVersionCode = c.getLong(c.getColumnIndexOrThrow(WorkspaceCacheSchema.CLONE_COL_VERSION_CODE)),
                lastUpdateTimeMs = c.getLong(c.getColumnIndexOrThrow(WorkspaceCacheSchema.CLONE_COL_LAST_UPDATE_TIME_MS)),
                virtualAndroidId = c.getStringOrNull(WorkspaceCacheSchema.CLONE_COL_VIRTUAL_ANDROID_ID),
                virtualOaid = c.getStringOrNull(WorkspaceCacheSchema.CLONE_COL_VIRTUAL_OAID),
                virtualVaid = c.getStringOrNull(WorkspaceCacheSchema.CLONE_COL_VIRTUAL_VAID),
                virtualAaid = c.getStringOrNull(WorkspaceCacheSchema.CLONE_COL_VIRTUAL_AAID),
                virtualHardwareSerial = c.getStringOrNull(WorkspaceCacheSchema.CLONE_COL_VIRTUAL_HARDWARE_SERIAL),
                profileDigest = c.getString(c.getColumnIndexOrThrow(WorkspaceCacheSchema.CLONE_COL_PROFILE_DIGEST)),
                syncStatus = c.getString(c.getColumnIndexOrThrow(WorkspaceCacheSchema.CLONE_COL_SYNC_STATUS)),
                addedPermissionsJson = c.getString(c.getColumnIndexOrThrow(WorkspaceCacheSchema.CLONE_COL_ADDED_PERMISSIONS)),
                addedForegroundServiceTypes = c.getInt(c.getColumnIndexOrThrow(WorkspaceCacheSchema.CLONE_COL_ADDED_FGS_TYPES)),
                installedPermissionsJson = c.getStringOrNull(WorkspaceCacheSchema.CLONE_COL_INSTALLED_PERMISSIONS),
                installedForegroundServiceTypes = c.getIntOrNull(WorkspaceCacheSchema.CLONE_COL_INSTALLED_FGS_TYPES),
            )
        }

        return WorkspaceCacheRows(
            meta = meta,
            sourceApps = sourceApps,
            cloneGroups = cloneGroups,
            cloneInstances = cloneInstances,
        )
    }

    private inline fun <T> readTableRows(
        db: SQLiteDatabase,
        table: String,
        mapper: (Cursor) -> T,
    ): List<T> {
        val result = mutableListOf<T>()
        db.query(table, null, null, null, null, null, null).use { cursor ->
            while (cursor.moveToNext()) {
                result += mapper(cursor)
            }
        }
        return result
    }

    private fun Cursor.getStringOrNull(columnName: String): String? {
        val idx = getColumnIndexOrThrow(columnName)
        return if (isNull(idx)) null else getString(idx)
    }

    private fun Cursor.getLongOrNull(columnName: String): Long? {
        val idx = getColumnIndexOrThrow(columnName)
        return if (isNull(idx)) null else getLong(idx)
    }

    private fun Cursor.getIntOrNull(columnName: String): Int? {
        val idx = getColumnIndexOrThrow(columnName)
        return if (isNull(idx)) null else getInt(idx)
    }

    private class CacheOpenHelper(
        context: Context,
        databaseName: String,
    ) : SQLiteOpenHelper(
        context,
        databaseName,
        null,
        WorkspaceCacheSchema.DATABASE_VERSION,
        DefaultDatabaseErrorHandler(),
    ) {
        override fun onCreate(db: SQLiteDatabase) {
            for (stmt in WorkspaceCacheSchema.CREATE_STATEMENTS) {
                db.execSQL(stmt)
            }
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            rebuildSchema(db)
        }

        override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            rebuildSchema(db)
        }

        private fun rebuildSchema(db: SQLiteDatabase) {
            for (table in WorkspaceCacheSchema.TABLES_IN_DELETE_ORDER) {
                db.execSQL("DROP TABLE IF EXISTS $table")
            }
            onCreate(db)
        }
    }

    companion object {
        private const val TAG = "WorkspaceCacheStore"
        private const val SQLITE_IN_CLAUSE_CHUNK_SIZE = 200

        @Volatile
        private var sharedInstance: SqliteWorkspaceCacheStore? = null

        fun shared(context: Context): SqliteWorkspaceCacheStore {
            val existing = sharedInstance
            if (existing != null) return existing
            return synchronized(this) {
                sharedInstance ?: SqliteWorkspaceCacheStore(context.applicationContext ?: context).also {
                    sharedInstance = it
                }
            }
        }
    }
}
