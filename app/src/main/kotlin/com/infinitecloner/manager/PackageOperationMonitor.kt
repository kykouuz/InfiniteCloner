package com.infinitecloner.manager

import android.os.SystemClock

internal enum class PackageOperationType {
    UNINSTALL,
    INSTALL,
}

internal enum class PackageMonitorStatus {
    SUCCEEDED,
    CANCELLED,
    TIMED_OUT,
    FAILED,
}

internal data class PackageMonitorOutcome(
    val status: PackageMonitorStatus,
    val message: String? = null,
)

internal data class PackageSnapshot(
    val isInstalled: Boolean,
    val lastUpdateTimeMs: Long = 0L,
    val versionCode: Long = 0L,
)

internal data class ForegroundStateSnapshot(
    val isResumed: Boolean,
    val hasWindowFocus: Boolean,
    val pauseCount: Long,
    val focusLossCount: Long,
)

internal interface MonitorSignalWaiter {
    fun nowMs(): Long
    fun awaitNext(maxWaitMs: Long, isWakeupPending: () -> Boolean)
    fun wakeUp()
}

internal class SystemMonitorSignalWaiter(
    private val monotonicClockMs: () -> Long = { SystemClock.elapsedRealtime() },
) : MonitorSignalWaiter {
    private val lock = Object()
    private var wakeupPending = false

    override fun nowMs(): Long = monotonicClockMs()

    override fun awaitNext(maxWaitMs: Long, isWakeupPending: () -> Boolean) {
        if (maxWaitMs <= 0L) return
        synchronized(lock) {
            if (!wakeupPending && !isWakeupPending()) {
                lock.wait(maxWaitMs)
            }
            wakeupPending = false
        }
    }

    override fun wakeUp() {
        synchronized(lock) {
            wakeupPending = true
            lock.notifyAll()
        }
    }
}

internal interface MonitorSessionControl {
    fun notifyConfirmUiLaunched()
    fun notifyPackageRemovedBroadcast()
    fun notifyPackageUpdatedBroadcast()
    fun notifyForegroundChanged()
    fun notifyCallbackSucceeded()
    fun notifyCallbackCancelled(message: String? = null)
    fun notifyCallbackFailed(message: String? = null)
}

/**
 * Coordinates PackageInstaller callbacks, system package broadcasts, PackageManager state polling,
 * and manager foreground lifecycle so OEMs that swallow IntentSender callbacks (e.g. ColorOS/OriginOS)
 * never stall for 180s or violate Android 14/15 BAL rules across queued operations.
 */
internal class PackageOperationMonitor(
    private val signalWaiter: MonitorSignalWaiter = SystemMonitorSignalWaiter(),
    private val uninstallForegroundGraceMs: Long = DEFAULT_UNINSTALL_FOREGROUND_GRACE_MS,
    private val installForegroundGraceMs: Long = DEFAULT_INSTALL_FOREGROUND_GRACE_MS,
    private val offscreenCompletionWrapUpMs: Long = DEFAULT_OFFSCREEN_WRAP_UP_MS,
    private val totalTimeoutMs: Long = DEFAULT_TOTAL_TIMEOUT_MS,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val confirmLaunchStallGraceMs: Long = DEFAULT_CONFIRM_LAUNCH_STALL_GRACE_MS,
) {

    fun awaitOperation(
        type: PackageOperationType,
        baselinePackage: PackageSnapshot,
        baselineForeground: ForegroundStateSnapshot,
        readPackageSnapshot: () -> PackageSnapshot,
        readForegroundState: () -> ForegroundStateSnapshot,
        dispatchOperation: (MonitorSessionControl) -> Boolean,
    ): PackageMonitorOutcome {
        val state = SessionEventState(signalWaiter)
        val startMs = signalWaiter.nowMs()
        val deadlineMs = startMs + totalTimeoutMs
        val foregroundGraceMs = when (type) {
            PackageOperationType.UNINSTALL -> uninstallForegroundGraceMs
            PackageOperationType.INSTALL -> installForegroundGraceMs
        }

        val dispatched = dispatchOperation(state)
        if (!dispatched) {
            val snapshot = state.snapshotAndClearWakeup()
            return when {
                snapshot.callbackCancelled -> PackageMonitorOutcome(
                    status = PackageMonitorStatus.CANCELLED,
                    message = snapshot.callbackMessage ?: defaultCancelMessage(type),
                )
                else -> PackageMonitorOutcome(
                    status = PackageMonitorStatus.FAILED,
                    message = snapshot.callbackMessage ?: defaultDispatchFailureMessage(type),
                )
            }
        }

        val baselinePauseCount = baselineForeground.pauseCount
        var baselineFocusLossCount: Long? = null
        var sawBackground = !baselineForeground.isResumed
        var completedDetectedAtMs: Long? = null
        var foregroundReturnedAtMs: Long? = null

        while (true) {
            val now = signalWaiter.nowMs()
            val pkgSnapshot = readPackageSnapshot()
            val fgSnapshot = readForegroundState()
            val events = state.snapshotAndClearWakeup()

            if (events.confirmUiLaunched && baselineFocusLossCount == null) {
                baselineFocusLossCount = fgSnapshot.focusLossCount
            }

            val isForeground = fgSnapshot.isResumed && (!events.confirmUiLaunched || fgSnapshot.hasWindowFocus)
            if (didEnterBackground(fgSnapshot, baselinePauseCount, baselineFocusLossCount)) {
                sawBackground = true
            }

            val targetCompleted = isTargetCompleted(type, baselinePackage, pkgSnapshot, events)
            if (targetCompleted) {
                if (completedDetectedAtMs == null) {
                    completedDetectedAtMs = now
                }
                if (isForeground || now - completedDetectedAtMs >= offscreenCompletionWrapUpMs) {
                    return PackageMonitorOutcome(status = PackageMonitorStatus.SUCCEEDED)
                }
            } else if (events.callbackCancelled) {
                return PackageMonitorOutcome(
                    status = PackageMonitorStatus.CANCELLED,
                    message = events.callbackMessage ?: defaultCancelMessage(type),
                )
            } else if (events.callbackFailed) {
                return PackageMonitorOutcome(
                    status = PackageMonitorStatus.FAILED,
                    message = events.callbackMessage ?: defaultFailureMessage(type),
                )
            } else {
                val graceEligible = isGraceCountdownEligible(
                    sawBackground = sawBackground,
                    isForeground = isForeground,
                    confirmUiLaunched = events.confirmUiLaunched,
                    confirmUiLaunchedAtMs = events.confirmUiLaunchedAtMs,
                    nowMs = now,
                )
                if (!isForeground) {
                    foregroundReturnedAtMs = null
                } else if (graceEligible) {
                    if (foregroundReturnedAtMs == null) {
                        foregroundReturnedAtMs = now
                    }
                    if (now - foregroundReturnedAtMs >= foregroundGraceMs) {
                        return PackageMonitorOutcome(
                            status = PackageMonitorStatus.CANCELLED,
                            message = defaultCancelMessage(type),
                        )
                    }
                }
            }

            if (now >= deadlineMs) {
                return PackageMonitorOutcome(
                    status = PackageMonitorStatus.TIMED_OUT,
                    message = "等待系统确认超时（${totalTimeoutMs / 1000} 秒）",
                )
            }

            val nextWaitMs = computeNextWaitMs(
                nowMs = now,
                deadlineMs = deadlineMs,
                completedDetectedAtMs = completedDetectedAtMs,
                foregroundReturnedAtMs = foregroundReturnedAtMs,
                foregroundGraceMs = foregroundGraceMs,
                sawBackground = sawBackground,
                isForeground = isForeground,
                confirmUiLaunched = events.confirmUiLaunched,
                confirmUiLaunchedAtMs = events.confirmUiLaunchedAtMs,
            )
            signalWaiter.awaitNext(nextWaitMs) { state.hasWakeupPending() }
        }
    }

    private fun didEnterBackground(
        fgSnapshot: ForegroundStateSnapshot,
        baselinePauseCount: Long,
        baselineFocusLossCount: Long?,
    ): Boolean {
        if (!fgSnapshot.isResumed) return true
        if (fgSnapshot.pauseCount > baselinePauseCount) return true
        return baselineFocusLossCount != null && fgSnapshot.focusLossCount > baselineFocusLossCount
    }

    private fun isTargetCompleted(
        type: PackageOperationType,
        baseline: PackageSnapshot,
        current: PackageSnapshot,
        events: SessionEventSnapshot,
    ): Boolean {
        if (events.callbackSucceeded) return true
        return when (type) {
            PackageOperationType.UNINSTALL ->
                events.packageRemovedBroadcast || !current.isInstalled
            PackageOperationType.INSTALL ->
                events.packageUpdatedBroadcast || isPackageUpdated(baseline, current)
        }
    }

    private fun isPackageUpdated(baseline: PackageSnapshot, current: PackageSnapshot): Boolean {
        if (!current.isInstalled) return false
        if (!baseline.isInstalled) return true
        return current.lastUpdateTimeMs != baseline.lastUpdateTimeMs ||
            current.versionCode != baseline.versionCode
    }

    private fun isGraceCountdownEligible(
        sawBackground: Boolean,
        isForeground: Boolean,
        confirmUiLaunched: Boolean,
        confirmUiLaunchedAtMs: Long?,
        nowMs: Long,
    ): Boolean {
        if (!isForeground) return false
        if (sawBackground) return true
        return confirmUiLaunched &&
            confirmUiLaunchedAtMs != null &&
            nowMs - confirmUiLaunchedAtMs >= confirmLaunchStallGraceMs
    }

    private fun computeNextWaitMs(
        nowMs: Long,
        deadlineMs: Long,
        completedDetectedAtMs: Long?,
        foregroundReturnedAtMs: Long?,
        foregroundGraceMs: Long,
        sawBackground: Boolean,
        isForeground: Boolean,
        confirmUiLaunched: Boolean,
        confirmUiLaunchedAtMs: Long?,
    ): Long {
        var next = minOf(pollIntervalMs, (deadlineMs - nowMs).coerceAtLeast(1L))
        if (completedDetectedAtMs != null) {
            val wrapUpRemaining = (completedDetectedAtMs + offscreenCompletionWrapUpMs) - nowMs
            next = minOf(next, wrapUpRemaining.coerceAtLeast(1L))
        }
        if (foregroundReturnedAtMs != null) {
            val graceRemaining = (foregroundReturnedAtMs + foregroundGraceMs) - nowMs
            next = minOf(next, graceRemaining.coerceAtLeast(1L))
        } else if (confirmUiLaunched && !sawBackground && confirmUiLaunchedAtMs != null && isForeground) {
            val stallRemaining = (confirmUiLaunchedAtMs + confirmLaunchStallGraceMs) - nowMs
            next = minOf(next, stallRemaining.coerceAtLeast(1L))
        }
        return next.coerceAtLeast(1L)
    }

    private fun defaultCancelMessage(type: PackageOperationType): String = when (type) {
        PackageOperationType.UNINSTALL -> "用户已取消卸载"
        PackageOperationType.INSTALL -> "用户已取消安装"
    }

    private fun defaultFailureMessage(type: PackageOperationType): String = when (type) {
        PackageOperationType.UNINSTALL -> "系统卸载器未完成卸载"
        PackageOperationType.INSTALL -> "系统安装器未完成安装"
    }

    private fun defaultDispatchFailureMessage(type: PackageOperationType): String = when (type) {
        PackageOperationType.UNINSTALL -> "无法拉起系统卸载确认界面"
        PackageOperationType.INSTALL -> "无法拉起系统安装确认界面"
    }

    private data class SessionEventSnapshot(
        val confirmUiLaunched: Boolean,
        val confirmUiLaunchedAtMs: Long?,
        val packageRemovedBroadcast: Boolean,
        val packageUpdatedBroadcast: Boolean,
        val callbackSucceeded: Boolean,
        val callbackCancelled: Boolean,
        val callbackFailed: Boolean,
        val callbackMessage: String?,
    )

    private class SessionEventState(
        private val waiter: MonitorSignalWaiter,
    ) : MonitorSessionControl {
        private val lock = Any()
        private var confirmUiLaunched = false
        private var confirmUiLaunchedAtMs: Long? = null
        private var packageRemovedBroadcast = false
        private var packageUpdatedBroadcast = false
        private var callbackSucceeded = false
        private var callbackCancelled = false
        private var callbackFailed = false
        private var callbackMessage: String? = null
        private var wakeupPending = false

        override fun notifyConfirmUiLaunched() {
            synchronized(lock) {
                if (!confirmUiLaunched) {
                    confirmUiLaunched = true
                    confirmUiLaunchedAtMs = waiter.nowMs()
                }
                wakeupPending = true
            }
            waiter.wakeUp()
        }

        override fun notifyPackageRemovedBroadcast() {
            synchronized(lock) {
                packageRemovedBroadcast = true
                wakeupPending = true
            }
            waiter.wakeUp()
        }

        override fun notifyPackageUpdatedBroadcast() {
            synchronized(lock) {
                packageUpdatedBroadcast = true
                wakeupPending = true
            }
            waiter.wakeUp()
        }

        override fun notifyForegroundChanged() {
            synchronized(lock) {
                wakeupPending = true
            }
            waiter.wakeUp()
        }

        override fun notifyCallbackSucceeded() {
            synchronized(lock) {
                callbackSucceeded = true
                wakeupPending = true
            }
            waiter.wakeUp()
        }

        override fun notifyCallbackCancelled(message: String?) {
            synchronized(lock) {
                if (!callbackSucceeded && !callbackFailed) {
                    callbackCancelled = true
                    if (!message.isNullOrBlank()) callbackMessage = message
                }
                wakeupPending = true
            }
            waiter.wakeUp()
        }

        override fun notifyCallbackFailed(message: String?) {
            synchronized(lock) {
                if (!callbackSucceeded && !callbackCancelled) {
                    callbackFailed = true
                    if (!message.isNullOrBlank()) callbackMessage = message
                }
                wakeupPending = true
            }
            waiter.wakeUp()
        }

        fun hasWakeupPending(): Boolean = synchronized(lock) { wakeupPending }

        fun snapshotAndClearWakeup(): SessionEventSnapshot = synchronized(lock) {
            wakeupPending = false
            SessionEventSnapshot(
                confirmUiLaunched = confirmUiLaunched,
                confirmUiLaunchedAtMs = confirmUiLaunchedAtMs,
                packageRemovedBroadcast = packageRemovedBroadcast,
                packageUpdatedBroadcast = packageUpdatedBroadcast,
                callbackSucceeded = callbackSucceeded,
                callbackCancelled = callbackCancelled,
                callbackFailed = callbackFailed,
                callbackMessage = callbackMessage,
            )
        }
    }

    companion object {
        const val DEFAULT_UNINSTALL_FOREGROUND_GRACE_MS = 2_000L
        const val DEFAULT_INSTALL_FOREGROUND_GRACE_MS = 3_000L
        const val DEFAULT_OFFSCREEN_WRAP_UP_MS = 8_000L
        const val DEFAULT_TOTAL_TIMEOUT_MS = 180_000L
        const val DEFAULT_POLL_INTERVAL_MS = 200L
        const val DEFAULT_CONFIRM_LAUNCH_STALL_GRACE_MS = 2_000L
    }
}
