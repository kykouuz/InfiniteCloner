package com.infinitecloner.stub

import android.util.Log
import com.infinitecloner.core.runtime.CloneStoragePolicyContext
import com.infinitecloner.core.runtime.StubRuntime
import java.io.File

internal object NativeIoHook {
    private const val TAG = "NativeIoHook"

    @Volatile
    private var installed = false

    fun install(
        storageContext: CloneStoragePolicyContext,
        clonePrivateFilesDir: File,
    ): Boolean {
        if (installed) return true
        val rules = StubRuntime.nativeRedirectRules(storageContext)
        val sourcePrefixes = rules.map { it.sourcePrefix }.toTypedArray()
        val targetPrefixes = rules.map { it.targetPrefix }.toTypedArray()

        // Provide a fake /proc/self/cmdline containing sourcePackageName so in-process SDKs
        // (iJiami, JPush, Bugly, Umeng) recognize this clone process as the source app's main process.
        val fakeCmdlineFile = File(clonePrivateFilesDir, ".ic_fake_cmdline")
        runCatching {
            clonePrivateFilesDir.mkdirs()
            fakeCmdlineFile.writeBytes("${storageContext.sourcePackageName}\u0000".toByteArray(Charsets.UTF_8))
        }

        return try {
            System.loadLibrary("ic_iohook")
            val ok = nativeInstall(
                sourcePrefixes = sourcePrefixes,
                targetPrefixes = targetPrefixes,
                fakeCmdlinePath = fakeCmdlineFile.takeIf { it.isFile }?.absolutePath,
            )
            installed = ok
            Log.i(TAG, "Native arm64-v8a I/O hook installed=$ok rules=${rules.size}")
            ok
        } catch (t: Throwable) {
            Log.e(TAG, "Failed installing native I/O hook", t)
            false
        }
    }

    @JvmStatic
    private external fun nativeInstall(
        sourcePrefixes: Array<String>,
        targetPrefixes: Array<String>,
        fakeCmdlinePath: String?,
    ): Boolean
}
