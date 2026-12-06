package com.infinitecloner.stub

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import com.infinitecloner.core.runtime.StubRuntime

class StubBootstrapProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        verifyCallerIsManager(ctx)

        if (method != METHOD_READ_LATEST_CRASH) {
            return null
        }

        val snapshot = StubRuntime.readLatestCrashSnapshot(ctx.filesDir)
        return Bundle().apply {
            putBoolean(EXTRA_HAS_CRASH, snapshot != null)
            if (snapshot != null) {
                putString(EXTRA_SANITIZED_SUMMARY, snapshot.sanitizedSummary)
                putLong(EXTRA_RECORDED_AT_MS, snapshot.recordedAtEpochMs)
            }
        }
    }

    private fun verifyCallerIsManager(ctx: android.content.Context) {
        val callingUid = Binder.getCallingUid()
        if (callingUid == Process.myUid()) return
        val callerPackages = ctx.packageManager.getPackagesForUid(callingUid)
        if (callerPackages?.contains(MANAGER_PACKAGE_NAME) != true) {
            throw SecurityException("仅允许 InfiniteCloner 分身管理器读取脱敏崩溃诊断摘要")
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    companion object {
        private const val MANAGER_PACKAGE_NAME = "com.infinitecloner.manager"
        const val METHOD_READ_LATEST_CRASH = "read_latest_crash"
        const val EXTRA_HAS_CRASH = "has_crash"
        const val EXTRA_SANITIZED_SUMMARY = "sanitized_summary"
        const val EXTRA_RECORDED_AT_MS = "recorded_at_ms"
    }
}
