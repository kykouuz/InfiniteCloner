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
        if (maxWaitMs <= 0L || Thread.currentThread().isInterrupted) return
        synchronized(lock) {
            if (!wakeupPending && !isWakeupPending() && !Thread.currentThread().isInterrupted) {
                try {
                    lock.wait(maxWaitMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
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
    fun notifyConfirmUiLaunched(preLaunchForeground: ForegroundStateSnapshot? = null)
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
            return if (snapshot.callbackCancelled) {
                PackageMonitorOutcome(
                    status = PackageMonitorStatus.CANCELLED,
                    message = snapshot.callbackMessage ?: defaultCancelMessage(type),
                )
            } else {
                PackageMonitorOutcome(
                    status = PackageMonitorStatus.FAILED,
                    message = snapshot.callbackMessage ?: defaultDispatchFailureMessage(type),
                )
            }
        }

        val tracker = MonitorProgressState(fallbackBaselineForeground = baselineForeground)

        while (!Thread.currentThread().isInterrupted) {
            val now = signalWaiter.nowMs()
            val pkgSnapshot = readPackageSnapshot()
            val fgSnapshot = readForegroundState()
            val events = state.snapshotAndClearWakeup()

            val outcome = evaluateTick(
                type = type,
                baselinePackage = baselinePackage,
                pkgSnapshot = pkgSnapshot,
                fgSnapshot = fgSnapshot,
                events = events,
                tracker = tracker,
                nowMs = now,
                deadlineMs = deadlineMs,
                foregroundGraceMs = foregroundGraceMs,
            )
            if (outcome != null) {
                return outcome
            }

            val nextWaitMs = computeNextWaitMs(
                nowMs = now,
                deadlineMs = deadlineMs,
                foregroundGraceMs = foregroundGraceMs,
                tracker = tracker,
                events = events,
            )
            signalWaiter.awaitNext(nextWaitMs) { state.hasWakeupPending() }
        }

        return PackageMonitorOutcome(
            status = PackageMonitorStatus.CANCELLED,
            message = "操作已取消或中断",
        )
    }

    private fun evaluateTick(
        type: PackageOperationType,
        baselinePackage: PackageSnapshot,
        pkgSnapshot: PackageSnapshot,
        fgSnapshot: ForegroundStateSnapshot,
        events: SessionEventSnapshot,
        tracker: MonitorProgressState,
        nowMs: Long,
        deadlineMs: Long,
        foregroundGraceMs: Long,
    ): PackageMonitorOutcome? {
        tracker.syncConfirmBaseline(events, fgSnapshot)
        val isForeground = fgSnapshot.isResumed && (!events.confirmUiLaunched || fgSnapshot.hasWindowFocus)
        tracker.updateVisibility(fgSnapshot, events.confirmUiLaunched, isForeground)

        if (isTargetCompleted(type, baselinePackage, pkgSnapshot, events)) {
            if (tracker.completedDetectedAtMs == null) {
                tracker.completedDetectedAtMs = nowMs
            }
            if (isForeground || nowMs - tracker.completedDetectedAtMs!! >= offscreenCompletionWrapUpMs) {
                return PackageMonitorOutcome(status = PackageMonitorStatus.SUCCEEDED)
            }
        } else if (events.callbackCancelled) {
            return PackageMonitorOutcome(
                status = PackageMonitorStatus.CANCELLED,
                message = events.callbackMessage ?: defaultCancelMessage(type),
            )
        } else if (events.callbackFailed) {
            if (tracker.terminalFailureDetectedAtMs == null) {
                tracker.terminalFailureDetectedAtMs = nowMs
            }
            if (isForeground || nowMs - tracker.terminalFailureDetectedAtMs!! >= offscreenCompletionWrapUpMs) {
                return PackageMonitorOutcome(
                    status = PackageMonitorStatus.FAILED,
                    message = events.callbackMessage ?: defaultFailureMessage(type),
                )
            }
        } else if (isForeground && events.confirmUiLaunched && tracker.isGraceEligible(events, nowMs, confirmLaunchStallGraceMs)) {
            if (tracker.foregroundReturnedAtMs == null) {
                tracker.foregroundReturnedAtMs = nowMs
            }
            if (nowMs - tracker.foregroundReturnedAtMs!! >= foregroundGraceMs) {
                return PackageMonitorOutcome(
                    status = PackageMonitorStatus.CANCELLED,
                    message = defaultCancelMessage(type),
                )
            }
        } else {
            tracker.foregroundReturnedAtMs = null
        }

        if (nowMs >= deadlineMs) {
            return PackageMonitorOutcome(
                status = PackageMonitorStatus.TIMED_OUT,
                message = "等待系统确认超时（${totalTimeoutMs / 1000} 秒）",
            )
        }
        return null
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

    private fun computeNextWaitMs(
        nowMs: Long,
        deadlineMs: Long,
        foregroundGraceMs: Long,
        tracker: MonitorProgressState,
        events: SessionEventSnapshot,
    ): Long {
        var next = minOf(pollIntervalMs, (deadlineMs - nowMs).coerceAtLeast(1L))
        val terminalAtMs = tracker.completedDetectedAtMs ?: tracker.terminalFailureDetectedAtMs
        if (terminalAtMs != null) {
            val wrapUpRemaining = (terminalAtMs + offscreenCompletionWrapUpMs) - nowMs
            next = minOf(next, wrapUpRemaining.coerceAtLeast(1L))
        }
        val returnedAtMs = tracker.foregroundReturnedAtMs
        if (returnedAtMs != null) {
            val graceRemaining = (returnedAtMs + foregroundGraceMs) - nowMs
            next = minOf(next, graceRemaining.coerceAtLeast(1L))
        } else if (
            events.confirmUiLaunched &&
            !tracker.sawBackgroundAfterConfirm &&
            events.confirmUiLaunchedAtMs != null &&
            tracker.lastObservedForeground
        ) {
            val stallRemaining = (events.confirmUiLaunchedAtMs + confirmLaunchStallGraceMs) - nowMs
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

    private class MonitorProgressState(
        private val fallbackBaselineForeground: ForegroundStateSnapshot,
    ) {
        var confirmBaseline: ForegroundStateSnapshot? = null
        var sawBackgroundAfterConfirm: Boolean = false
        var lastObservedForeground: Boolean = fallbackBaselineForeground.isResumed
        var completedDetectedAtMs: Long? = null
        var terminalFailureDetectedAtMs: Long? = null
        var foregroundReturnedAtMs: Long? = null

        fun syncConfirmBaseline(
            events: SessionEventSnapshot,
            currentForeground: ForegroundStateSnapshot,
        ) {
            if (events.confirmUiLaunched && confirmBaseline == null) {
                confirmBaseline = events.confirmPreLaunchForeground ?: fallbackBaselineForeground
                val baseline = confirmBaseline!!
                if (!currentForeground.isResumed ||
                    currentForeground.pauseCount > baseline.pauseCount ||
                    currentForeground.focusLossCount > baseline.focusLossCount
                ) {
                    sawBackgroundAfterConfirm = true
                }
            }
        }

        fun updateVisibility(
            fgSnapshot: ForegroundStateSnapshot,
            confirmUiLaunched: Boolean,
            isForeground: Boolean,
        ) {
            lastObservedForeground = isForeground
            if (!isForeground) {
                foregroundReturnedAtMs = null
            }
            if (confirmUiLaunched) {
                val baseline = confirmBaseline ?: fallbackBaselineForeground
                if (!fgSnapshot.isResumed ||
                    fgSnapshot.pauseCount > baseline.pauseCount ||
                    fgSnapshot.focusLossCount > baseline.focusLossCount
                ) {
                    sawBackgroundAfterConfirm = true
                }
            }
        }

        fun isGraceEligible(
            events: SessionEventSnapshot,
            nowMs: Long,
            confirmLaunchStallGraceMs: Long,
        ): Boolean {
            if (!lastObservedForeground || !events.confirmUiLaunched) return false
            if (sawBackgroundAfterConfirm) return true
            val launchedAt = events.confirmUiLaunchedAtMs ?: return false
            return nowMs - launchedAt >= confirmLaunchStallGraceMs
        }
    }

    private data class SessionEventSnapshot(
        val confirmUiLaunched: Boolean,
        val confirmUiLaunchedAtMs: Long?,
        val confirmPreLaunchForeground: ForegroundStateSnapshot?,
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
        private var confirmPreLaunchForeground: ForegroundStateSnapshot? = null
        private var packageRemovedBroadcast = false
        private var packageUpdatedBroadcast = false
        private var callbackSucceeded = false
        private var callbackCancelled = false
        private var callbackFailed = false
        private var callbackMessage: String? = null
        private var wakeupPending = false

        override fun notifyConfirmUiLaunched(preLaunchForeground: ForegroundStateSnapshot?) {
            synchronized(lock) {
                if (!confirmUiLaunched) {
                    confirmUiLaunched = true
                    confirmUiLaunchedAtMs = waiter.nowMs()
                    confirmPreLaunchForeground = preLaunchForeground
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
                confirmPreLaunchForeground = confirmPreLaunchForeground,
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
