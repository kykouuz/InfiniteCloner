package com.infinitecloner.manager

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Receives Android PackageInstaller session callbacks for orderly non-Shizuku fallback installs
 * and uninstalls. Prefers launching the confirmation UI via the registered resumed host Activity to
 * satisfy Android 14/15 Background Activity Launch (BAL) rules across multi-APK fallback batches,
 * while forwarding confirmation and terminal status events to the active PackageOperationMonitor.
 */
class SystemInstallResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_INSTALL_RESULT) return
        val token = intent.getStringExtra(EXTRA_SESSION_TOKEN) ?: return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val statusMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)

        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirmIntent != null && launchConfirmUi(context, confirmIntent)) {
                    pending[token]?.notifyConfirmUiLaunched()
                } else {
                    complete(token, SystemCallbackResult.FAILED, "无法拉起系统确认界面")
                }
            }

            PackageInstaller.STATUS_SUCCESS ->
                complete(token, SystemCallbackResult.SUCCEEDED, statusMessage)

            PackageInstaller.STATUS_FAILURE_ABORTED ->
                complete(token, SystemCallbackResult.CANCELLED, statusMessage ?: "用户已取消操作")

            else -> {
                val result = if (status == PackageInstaller.STATUS_FAILURE && isCancellationMessage(statusMessage)) {
                    SystemCallbackResult.CANCELLED
                } else {
                    SystemCallbackResult.FAILED
                }
                complete(token, result, statusMessage)
            }
        }
    }

    private fun launchConfirmUi(context: Context, confirmIntent: Intent): Boolean {
        val hostActivity = foregroundActivityRef.get()?.get()
        if (hostActivity != null &&
            !hostActivity.isFinishing &&
            !hostActivity.isDestroyed &&
            AppForegroundTracker.isHostResumed()
        ) {
            if (startFromHostActivity(hostActivity, confirmIntent)) {
                return true
            }
        }

        val fallbackIntent = Intent(confirmIntent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(fallbackIntent)
            true
        }.getOrDefault(false)
    }

    private fun startFromHostActivity(hostActivity: Activity, confirmIntent: Intent): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return runCatching {
                hostActivity.startActivity(confirmIntent)
                true
            }.getOrDefault(false)
        }
        val latch = CountDownLatch(1)
        var launched = false
        Handler(Looper.getMainLooper()).post {
            launched = runCatching {
                hostActivity.startActivity(confirmIntent)
                true
            }.getOrDefault(false)
            latch.countDown()
        }
        latch.await(500L, TimeUnit.MILLISECONDS)
        return launched
    }

    private fun isCancellationMessage(statusMessage: String?): Boolean {
        val normalized = statusMessage?.trim()?.lowercase() ?: return false
        return normalized.contains("abort") ||
            normalized.contains("cancel") ||
            normalized.contains("取消")
    }

    internal enum class SystemCallbackResult {
        SUCCEEDED,
        CANCELLED,
        FAILED,
    }

    internal class PendingOperation(
        private val sessionControl: MonitorSessionControl,
    ) {
        fun notifyConfirmUiLaunched() {
            sessionControl.notifyConfirmUiLaunched()
        }

        fun finish(result: SystemCallbackResult, message: String?) {
            when (result) {
                SystemCallbackResult.SUCCEEDED -> sessionControl.notifyCallbackSucceeded()
                SystemCallbackResult.CANCELLED -> sessionControl.notifyCallbackCancelled(message)
                SystemCallbackResult.FAILED -> sessionControl.notifyCallbackFailed(message)
            }
        }
    }

    companion object {
        const val ACTION_INSTALL_RESULT = "com.infinitecloner.manager.action.SYSTEM_INSTALL_RESULT"
        const val EXTRA_SESSION_TOKEN = "extra_session_token"

        private val pending = ConcurrentHashMap<String, PendingOperation>()
        private val foregroundActivityRef = AtomicReference<WeakReference<Activity>?>(null)

        fun setForegroundActivity(activity: Activity?) {
            foregroundActivityRef.set(activity?.let { WeakReference(it) })
        }

        fun clearForegroundActivity(activity: Activity) {
            val current = foregroundActivityRef.get()
            if (current?.get() === activity) {
                foregroundActivityRef.compareAndSet(current, null)
            }
        }

        internal fun registerPending(token: String, sessionControl: MonitorSessionControl) {
            pending[token] = PendingOperation(sessionControl)
        }

        fun unregisterPending(token: String) {
            pending.remove(token)
        }

        private fun complete(token: String, result: SystemCallbackResult, message: String?) {
            val handle = pending.remove(token) ?: return
            handle.finish(result, message)
        }
    }
}
