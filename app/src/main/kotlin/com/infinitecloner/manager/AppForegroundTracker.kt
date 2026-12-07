package com.infinitecloner.manager

import android.app.Activity
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Tracks the manager Activity's resumed and window-focus state so queued non-Shizuku
 * package confirmations wait until the manager returns to the foreground (avoiding Android 14/15
 * BAL blocks) and can detect OEM-swallowed cancellations after returning.
 */
internal object AppForegroundTracker {

    private val lock = Any()
    private var hostActivityRef: WeakReference<Activity>? = null
    private var isResumed: Boolean = false
    private var hasWindowFocus: Boolean = false
    private var pauseCount: Long = 0L
    private var focusLossCount: Long = 0L
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    fun onActivityStarted(activity: Activity) {
        synchronized(lock) {
            hostActivityRef = WeakReference(activity)
        }
    }

    fun onActivityResumed(activity: Activity) {
        synchronized(lock) {
            hostActivityRef = WeakReference(activity)
            isResumed = true
        }
        notifyListeners()
    }

    fun onActivityPaused(activity: Activity) {
        val changed = synchronized(lock) {
            val current = hostActivityRef?.get()
            if (current == null || current === activity) {
                isResumed = false
                pauseCount++
                true
            } else {
                false
            }
        }
        if (changed) notifyListeners()
    }

    fun onActivityWindowFocusChanged(activity: Activity, hasFocus: Boolean) {
        val changed = synchronized(lock) {
            val current = hostActivityRef?.get()
            if (current == null || current === activity) {
                if (hasFocus) {
                    hostActivityRef = WeakReference(activity)
                } else if (hasWindowFocus) {
                    focusLossCount++
                }
                hasWindowFocus = hasFocus
                true
            } else {
                false
            }
        }
        if (changed) notifyListeners()
    }

    fun onActivityDestroyed(activity: Activity) {
        val changed = synchronized(lock) {
            if (hostActivityRef?.get() === activity) {
                hostActivityRef = null
                if (isResumed) {
                    isResumed = false
                    pauseCount++
                }
                if (hasWindowFocus) {
                    hasWindowFocus = false
                    focusLossCount++
                }
                true
            } else {
                false
            }
        }
        if (changed) notifyListeners()
    }

    fun snapshot(): ForegroundStateSnapshot = synchronized(lock) {
        ForegroundStateSnapshot(
            isResumed = isResumed,
            hasWindowFocus = hasWindowFocus,
            pauseCount = pauseCount,
            focusLossCount = focusLossCount,
        )
    }

    fun isHostResumed(): Boolean = synchronized(lock) {
        val activity = hostActivityRef?.get()
        isResumed && activity != null && !activity.isFinishing && !activity.isDestroyed
    }

    fun addListener(listener: () -> Unit): AutoCloseable {
        listeners += listener
        return AutoCloseable { listeners -= listener }
    }

    private fun notifyListeners() {
        for (listener in listeners) {
            runCatching { listener() }
        }
    }
}
