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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Receives Android PackageInstaller session callbacks for orderly non-Shizuku fallback installs
 * and uninstalls. Always launches confirmation UI from the resumed host Activity (deferring until
 * onResume if the app is off-screen) so Android 14/15 Background Activity Launch (BAL) never
 * silently drops queued prompts.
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
                val sessionControl = pending[token] ?: return
                if (confirmIntent == null || !launchOrDeferConfirmUi(token, confirmIntent, sessionControl)) {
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

    private fun isCancellationMessage(statusMessage: String?): Boolean {
        val normalized = statusMessage?.trim()?.lowercase() ?: return false
        return normalized.contains("abort") ||
            normalized.contains("cancel") ||
            normalized.contains("取消")
    }

    private enum class SystemCallbackResult {
        SUCCEEDED,
        CANCELLED,
        FAILED,
    }

    private data class DeferredConfirm(
        val token: String,
        val confirmIntent: Intent,
        val sessionControl: MonitorSessionControl,
    )

    companion object {
        const val ACTION_INSTALL_RESULT = "com.infinitecloner.manager.action.SYSTEM_INSTALL_RESULT"
        const val EXTRA_SESSION_TOKEN = "extra_session_token"

        private val pending = ConcurrentHashMap<String, MonitorSessionControl>()
        private val deferredConfirms = ConcurrentHashMap<String, DeferredConfirm>()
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
            pending[token] = sessionControl
        }

        fun unregisterPending(token: String) {
            pending.remove(token)
            deferredConfirms.remove(token)
        }

        internal fun launchOrDeferConfirmUi(
            token: String,
            confirmIntent: Intent,
            sessionControl: MonitorSessionControl,
        ): Boolean {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                return launchOrDeferOnMainThread(token, confirmIntent, sessionControl)
            }
            val latch = CountDownLatch(1)
            val result = AtomicBoolean(false)
            val posted = Handler(Looper.getMainLooper()).post {
                result.set(launchOrDeferOnMainThread(token, confirmIntent, sessionControl))
                latch.countDown()
            }
            if (!posted) return false
            latch.await(2_000L, TimeUnit.MILLISECONDS)
            return result.get()
        }

        fun dispatchDeferredConfirmIfAny(activity: Activity) {
            if (activity.isFinishing || activity.isDestroyed || !AppForegroundTracker.isHostResumed()) return
            for (token in deferredConfirms.keys.toList()) {
                val entry = deferredConfirms.remove(token) ?: continue
                if (!pending.containsKey(token)) continue
                val preLaunchFg = AppForegroundTracker.snapshot()
                val launched = runCatching {
                    activity.startActivity(entry.confirmIntent)
                    true
                }.getOrDefault(false)
                if (launched) {
                    entry.sessionControl.notifyConfirmUiLaunched(preLaunchFg)
                    return
                }
                complete(token, SystemCallbackResult.FAILED, "无法拉起系统确认界面")
            }
        }

        private fun launchOrDeferOnMainThread(
            token: String,
            confirmIntent: Intent,
            sessionControl: MonitorSessionControl,
        ): Boolean {
            val hostActivity = foregroundActivityRef.get()?.get()
            if (hostActivity != null &&
                !hostActivity.isFinishing &&
                !hostActivity.isDestroyed &&
                AppForegroundTracker.isHostResumed()
            ) {
                val preLaunchFg = AppForegroundTracker.snapshot()
                val started = runCatching {
                    hostActivity.startActivity(confirmIntent)
                    true
                }.getOrDefault(false)
                if (started) {
                    sessionControl.notifyConfirmUiLaunched(preLaunchFg)
                }
                return started
            }

            if (!pending.containsKey(token)) return false
            deferredConfirms[token] = DeferredConfirm(
                token = token,
                confirmIntent = confirmIntent,
                sessionControl = sessionControl,
            )
            return true
        }

        private fun complete(token: String, result: SystemCallbackResult, message: String?) {
            deferredConfirms.remove(token)
            val sessionControl = pending.remove(token) ?: return
            when (result) {
                SystemCallbackResult.SUCCEEDED -> sessionControl.notifyCallbackSucceeded()
                SystemCallbackResult.CANCELLED -> sessionControl.notifyCallbackCancelled(message)
                SystemCallbackResult.FAILED -> sessionControl.notifyCallbackFailed(message)
            }
        }
    }
}
