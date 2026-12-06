package com.infinitecloner.stub

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.database.Cursor
import android.net.Uri
import com.infinitecloner.core.runtime.BootstrapDecision
import java.io.File

internal object StubRuntimeSession {
    @Volatile
    var decision: BootstrapDecision? = null

    @Volatile
    var clonePackageName: String = ""

    @Volatile
    var targetPackageName: String? = null

    @Volatile
    var privateFilesDir: File? = null

    @Volatile
    var cloneClassLoader: ClassLoader? = null

    @Volatile
    var stubApplicationInfo: ApplicationInfo? = null

    @Volatile
    var sourceActivities: Map<String, ActivityInfo> = emptyMap()

    @Volatile
    var sourceApplicationTheme: Int = 0
}

class StubBootstrapProvider : ContentProvider() {
    override fun onCreate(): Boolean = true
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
}
