package com.infinitecloner.manager

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Receives Android PackageInstaller session callbacks for orderly non-Shizuku fallback installs.
 * Launches the system confirmation UI on STATUS_PENDING_USER_ACTION and unblocks the batch queue
 * only once the user completes or cancels the current APK installation.
 */
class SystemInstallResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_INSTALL_RESULT) return
        val token = intent.getStringExtra(EXTRA_SESSION_TOKEN) ?: return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)

        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirmIntent != null) {
                    confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(confirmIntent) }.onFailure {
                        complete(token, succeeded = false)
                    }
                } else {
                    complete(token, succeeded = false)
                }
            }

            PackageInstaller.STATUS_SUCCESS -> complete(token, succeeded = true)

            else -> complete(token, succeeded = false)
        }
    }

    companion object {
        const val ACTION_INSTALL_RESULT = "com.infinitecloner.manager.action.SYSTEM_INSTALL_RESULT"
        const val EXTRA_SESSION_TOKEN = "extra_session_token"

        private val pending = ConcurrentHashMap<String, PendingInstall>()

        fun registerPending(token: String): PendingInstall {
            val handle = PendingInstall()
            pending[token] = handle
            return handle
        }

        fun unregisterPending(token: String) {
            pending.remove(token)
        }

        private fun complete(token: String, succeeded: Boolean) {
            val handle = pending.remove(token) ?: return
            handle.finish(succeeded)
        }
    }

    class PendingInstall {
        private val latch = CountDownLatch(1)
        private val result = AtomicBoolean(false)

        fun finish(succeeded: Boolean) {
            result.set(succeeded)
            latch.countDown()
        }

        fun await(timeoutSeconds: Long): Boolean {
            val completed = latch.await(timeoutSeconds, TimeUnit.SECONDS)
            return completed && result.get()
        }
    }
}
