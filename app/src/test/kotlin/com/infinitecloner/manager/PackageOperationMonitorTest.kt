package com.infinitecloner.manager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.PriorityQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class PackageOperationMonitorTest {

    @Test
    fun uninstallSucceedsImmediatelyWhenPackageRemovedAndManagerReturnsToForegroundDespiteLostCallback() {
        val driver = FakeMonitorDriver()
        val monitor = PackageOperationMonitor(signalWaiter = driver.waiter)

        // System dialog opens at 100ms; package removed at 1200ms while still on OEM completion screen;
        // user returns to manager at 2500ms; PackageInstaller callback is completely swallowed.
        driver.scheduleBackground(atMs = 100L)
        driver.scheduleAt(1200L) {
            driver.pkg = PackageSnapshot(isInstalled = false)
            driver.session?.notifyPackageRemovedBroadcast()
        }
        driver.scheduleForegroundReturn(atMs = 2500L)

        val outcome = monitor.awaitOperation(
            type = PackageOperationType.UNINSTALL,
            baselinePackage = driver.pkg,
            baselineForeground = driver.foreground,
            readPackageSnapshot = { driver.pkg },
            readForegroundState = { driver.foreground },
            dispatchOperation = { session ->
                driver.session = session
                driver.scheduleAt(40L) { session.notifyConfirmUiLaunched() }
                true
            },
        )

        assertEquals(PackageMonitorStatus.SUCCEEDED, outcome.status)
        assertEquals(2500L, driver.waiter.nowMs())
    }

    @Test
    fun uninstallWaitsForForegroundReturnEvenWhenSuccessCallbackArrivesOffScreenToAvoidBalBlock() {
        val driver = FakeMonitorDriver()
        val monitor = PackageOperationMonitor(signalWaiter = driver.waiter)

        driver.scheduleBackground(atMs = 80L)
        driver.scheduleAt(1000L) {
            driver.pkg = PackageSnapshot(isInstalled = false)
            driver.session?.notifyCallbackSucceeded()
        }
        driver.scheduleForegroundReturn(atMs = 2300L)

        val outcome = monitor.awaitOperation(
            type = PackageOperationType.UNINSTALL,
            baselinePackage = driver.pkg,
            baselineForeground = driver.foreground,
            readPackageSnapshot = { driver.pkg },
            readForegroundState = { driver.foreground },
            dispatchOperation = { session ->
                driver.session = session
                driver.scheduleAt(30L) { session.notifyConfirmUiLaunched() }
                true
            },
        )

        assertEquals(PackageMonitorStatus.SUCCEEDED, outcome.status)
        assertEquals(2300L, driver.waiter.nowMs())
    }

    @Test
    fun uninstallReturnsCancelledAfter2SecondGraceWhenUserCancelsAndReturnsToForeground() {
        val driver = FakeMonitorDriver()
        val monitor = PackageOperationMonitor(signalWaiter = driver.waiter)

        driver.scheduleBackground(atMs = 100L)
        // User taps Cancel at 1400ms and returns to manager; callback is swallowed and package remains installed.
        driver.scheduleForegroundReturn(atMs = 1400L)

        val outcome = monitor.awaitOperation(
            type = PackageOperationType.UNINSTALL,
            baselinePackage = driver.pkg,
            baselineForeground = driver.foreground,
            readPackageSnapshot = { driver.pkg },
            readForegroundState = { driver.foreground },
            dispatchOperation = { session ->
                driver.session = session
                driver.scheduleAt(40L) { session.notifyConfirmUiLaunched() }
                true
            },
        )

        assertEquals(PackageMonitorStatus.CANCELLED, outcome.status)
        assertEquals(3400L, driver.waiter.nowMs())
    }

    @Test
    fun uninstallSucceedsIfPackageRemovalCompletesWithin2SecondForegroundGrace() {
        val driver = FakeMonitorDriver()
        val monitor = PackageOperationMonitor(signalWaiter = driver.waiter)

        driver.scheduleBackground(atMs = 100L)
        driver.scheduleForegroundReturn(atMs = 1500L)
        // PackageManager finishes removal 1.2s after dialog closed
        driver.scheduleAt(2700L) {
            driver.pkg = PackageSnapshot(isInstalled = false)
        }

        val outcome = monitor.awaitOperation(
            type = PackageOperationType.UNINSTALL,
            baselinePackage = driver.pkg,
            baselineForeground = driver.foreground,
            readPackageSnapshot = { driver.pkg },
            readForegroundState = { driver.foreground },
            dispatchOperation = { session ->
                driver.session = session
                driver.scheduleAt(40L) { session.notifyConfirmUiLaunched() }
                true
            },
        )

        assertEquals(PackageMonitorStatus.SUCCEEDED, outcome.status)
        assertEquals(2700L, driver.waiter.nowMs())
    }

    @Test
    fun uninstallCompletesAfter8SecondOffscreenWrapUpWhenUserNeverReturnsToForeground() {
        val driver = FakeMonitorDriver()
        val monitor = PackageOperationMonitor(signalWaiter = driver.waiter)

        driver.scheduleBackground(atMs = 100L)
        driver.scheduleAt(2000L) {
            driver.pkg = PackageSnapshot(isInstalled = false)
            driver.session?.notifyPackageRemovedBroadcast()
        }

        val outcome = monitor.awaitOperation(
            type = PackageOperationType.UNINSTALL,
            baselinePackage = driver.pkg,
            baselineForeground = driver.foreground,
            readPackageSnapshot = { driver.pkg },
            readForegroundState = { driver.foreground },
            dispatchOperation = { session ->
                driver.session = session
                driver.scheduleAt(40L) { session.notifyConfirmUiLaunched() }
                true
            },
        )

        assertEquals(PackageMonitorStatus.SUCCEEDED, outcome.status)
        assertEquals(10_000L, driver.waiter.nowMs())
    }

    @Test
    fun uninstallTimesOutAt180SecondsWhenUserNeverActsOnSystemDialog() {
        val driver = FakeMonitorDriver()
        val monitor = PackageOperationMonitor(signalWaiter = driver.waiter)

        driver.scheduleBackground(atMs = 100L)

        val outcome = monitor.awaitOperation(
            type = PackageOperationType.UNINSTALL,
            baselinePackage = driver.pkg,
            baselineForeground = driver.foreground,
            readPackageSnapshot = { driver.pkg },
            readForegroundState = { driver.foreground },
            dispatchOperation = { session ->
                driver.session = session
                driver.scheduleAt(40L) { session.notifyConfirmUiLaunched() }
                true
            },
        )

        assertEquals(PackageMonitorStatus.TIMED_OUT, outcome.status)
        assertEquals(180_000L, driver.waiter.nowMs())
    }

    @Test
    fun installOverlayUpgradeSucceedsWhenLastUpdateTimeAdvancesAndManagerReturnsToForeground() {
        val driver = FakeMonitorDriver(
            initialPkg = PackageSnapshot(isInstalled = true, lastUpdateTimeMs = 5_000L, versionCode = 1L),
        )
        val monitor = PackageOperationMonitor(signalWaiter = driver.waiter)

        driver.scheduleBackground(atMs = 120L)
        driver.scheduleAt(1800L) {
            // Mid-replace transient absence must not be treated as complete
            driver.pkg = PackageSnapshot(isInstalled = false, lastUpdateTimeMs = 0L, versionCode = 0L)
        }
        driver.scheduleAt(2200L) {
            driver.pkg = PackageSnapshot(isInstalled = true, lastUpdateTimeMs = 9_999L, versionCode = 1L)
            driver.session?.notifyPackageUpdatedBroadcast()
        }
        driver.scheduleForegroundReturn(atMs = 2600L)

        val outcome = monitor.awaitOperation(
            type = PackageOperationType.INSTALL,
            baselinePackage = driver.pkg,
            baselineForeground = driver.foreground,
            readPackageSnapshot = { driver.pkg },
            readForegroundState = { driver.foreground },
            dispatchOperation = { session ->
                driver.session = session
                driver.scheduleAt(50L) { session.notifyConfirmUiLaunched() }
                true
            },
        )

        assertEquals(PackageMonitorStatus.SUCCEEDED, outcome.status)
        assertEquals(2600L, driver.waiter.nowMs())
    }

    @Test
    fun installReturnsCancelledAfter3SecondGraceWhenUserCancelsAndPackageUnchanged() {
        val driver = FakeMonitorDriver(
            initialPkg = PackageSnapshot(isInstalled = true, lastUpdateTimeMs = 5_000L, versionCode = 1L),
        )
        val monitor = PackageOperationMonitor(signalWaiter = driver.waiter)

        driver.scheduleBackground(atMs = 100L)
        driver.scheduleForegroundReturn(atMs = 2000L)

        val outcome = monitor.awaitOperation(
            type = PackageOperationType.INSTALL,
            baselinePackage = driver.pkg,
            baselineForeground = driver.foreground,
            readPackageSnapshot = { driver.pkg },
            readForegroundState = { driver.foreground },
            dispatchOperation = { session ->
                driver.session = session
                driver.scheduleAt(40L) { session.notifyConfirmUiLaunched() }
                true
            },
        )

        assertEquals(PackageMonitorStatus.CANCELLED, outcome.status)
        assertEquals(5000L, driver.waiter.nowMs())
    }

    @Test
    fun installSucceedsWithin3SecondForegroundGraceWhilePmFinishesCommit() {
        val driver = FakeMonitorDriver(
            initialPkg = PackageSnapshot(isInstalled = false),
        )
        val monitor = PackageOperationMonitor(signalWaiter = driver.waiter)

        driver.scheduleBackground(atMs = 100L)
        driver.scheduleForegroundReturn(atMs = 2000L)
        // New clone package finishes registering 2.5s after returning to foreground (still inside 3s grace)
        driver.scheduleAt(4500L) {
            driver.pkg = PackageSnapshot(isInstalled = true, lastUpdateTimeMs = 4500L, versionCode = 1L)
        }

        val outcome = monitor.awaitOperation(
            type = PackageOperationType.INSTALL,
            baselinePackage = driver.pkg,
            baselineForeground = driver.foreground,
            readPackageSnapshot = { driver.pkg },
            readForegroundState = { driver.foreground },
            dispatchOperation = { session ->
                driver.session = session
                driver.scheduleAt(40L) { session.notifyConfirmUiLaunched() }
                true
            },
        )

        assertEquals(PackageMonitorStatus.SUCCEEDED, outcome.status)
        assertEquals(4500L, driver.waiter.nowMs())
    }

    @Test
    fun silentUserActionNotRequiredOverlayUpdateSucceedsWithoutLeavingForeground() {
        val driver = FakeMonitorDriver(
            initialPkg = PackageSnapshot(isInstalled = true, lastUpdateTimeMs = 5_000L, versionCode = 1L),
        )
        val monitor = PackageOperationMonitor(signalWaiter = driver.waiter)

        driver.scheduleAt(700L) {
            driver.pkg = PackageSnapshot(isInstalled = true, lastUpdateTimeMs = 7_700L, versionCode = 1L)
        }

        val outcome = monitor.awaitOperation(
            type = PackageOperationType.INSTALL,
            baselinePackage = driver.pkg,
            baselineForeground = driver.foreground,
            readPackageSnapshot = { driver.pkg },
            readForegroundState = { driver.foreground },
            dispatchOperation = { session ->
                driver.session = session
                true
            },
        )

        assertEquals(PackageMonitorStatus.SUCCEEDED, outcome.status)
        assertEquals(700L, driver.waiter.nowMs())
    }

    @Test
    fun leavingForegroundAgainResetsCancelGraceCountdownInsteadOfExpiringEarly() {
        val driver = FakeMonitorDriver()
        val monitor = PackageOperationMonitor(signalWaiter = driver.waiter)

        driver.scheduleBackground(atMs = 100L)
        driver.scheduleForegroundReturn(atMs = 1000L)
        // Leave foreground again 1.5s later before 2s grace elapses
        driver.scheduleBackground(atMs = 2500L)
        // Come back at 4000ms -> full 2s countdown restarts from 4000ms -> expires at 6000ms
        driver.scheduleForegroundReturn(atMs = 4000L)

        val outcome = monitor.awaitOperation(
            type = PackageOperationType.UNINSTALL,
            baselinePackage = driver.pkg,
            baselineForeground = driver.foreground,
            readPackageSnapshot = { driver.pkg },
            readForegroundState = { driver.foreground },
            dispatchOperation = { session ->
                driver.session = session
                driver.scheduleAt(40L) { session.notifyConfirmUiLaunched() }
                true
            },
        )

        assertEquals(PackageMonitorStatus.CANCELLED, outcome.status)
        assertEquals(6000L, driver.waiter.nowMs())
    }

    @Test
    fun fastBackgroundToForegroundTransitionBetweenPollTicksStillTriggersCancelGrace() {
        val driver = FakeMonitorDriver()
        val monitor = PackageOperationMonitor(signalWaiter = driver.waiter)

        // Between 0ms and 200ms, user went to background and immediately came back
        driver.scheduleAt(80L) {
            driver.foreground = driver.foreground.copy(
                isResumed = true,
                hasWindowFocus = true,
                pauseCount = 1L,
                focusLossCount = 1L,
            )
        }

        val outcome = monitor.awaitOperation(
            type = PackageOperationType.UNINSTALL,
            baselinePackage = driver.pkg,
            baselineForeground = driver.foreground,
            readPackageSnapshot = { driver.pkg },
            readForegroundState = { driver.foreground },
            dispatchOperation = { session ->
                driver.session = session
                driver.scheduleAt(40L) { session.notifyConfirmUiLaunched() }
                true
            },
        )

        assertEquals(PackageMonitorStatus.CANCELLED, outcome.status)
        assertEquals(2080L, driver.waiter.nowMs())
    }

    @Test
    fun distinguishesExplicitAbortedCallbackFromNonCancelFailureCallback() {
        val abortDriver = FakeMonitorDriver(initialPkg = PackageSnapshot(isInstalled = false))
        val abortMonitor = PackageOperationMonitor(signalWaiter = abortDriver.waiter)
        abortDriver.scheduleBackground(atMs = 100L)
        abortDriver.scheduleAt(900L) {
            abortDriver.session?.notifyCallbackCancelled("STATUS_FAILURE_ABORTED")
        }

        val abortOutcome = abortMonitor.awaitOperation(
            type = PackageOperationType.INSTALL,
            baselinePackage = abortDriver.pkg,
            baselineForeground = abortDriver.foreground,
            readPackageSnapshot = { abortDriver.pkg },
            readForegroundState = { abortDriver.foreground },
            dispatchOperation = { session ->
                abortDriver.session = session
                true
            },
        )
        assertEquals(PackageMonitorStatus.CANCELLED, abortOutcome.status)

        val failDriver = FakeMonitorDriver()
        val failMonitor = PackageOperationMonitor(signalWaiter = failDriver.waiter)
        failDriver.scheduleBackground(atMs = 100L)
        failDriver.scheduleAt(900L) {
            failDriver.session?.notifyCallbackFailed("INSTALL_FAILED_UPDATE_INCOMPATIBLE")
        }
        failDriver.scheduleForegroundReturn(atMs = 1500L)

        val failOutcome = failMonitor.awaitOperation(
            type = PackageOperationType.INSTALL,
            baselinePackage = failDriver.pkg,
            baselineForeground = failDriver.foreground,
            readPackageSnapshot = { failDriver.pkg },
            readForegroundState = { failDriver.foreground },
            dispatchOperation = { session ->
                failDriver.session = session
                true
            },
        )
        assertEquals(PackageMonitorStatus.FAILED, failOutcome.status)
        assertEquals(1500L, failDriver.waiter.nowMs())
        assertTrue(failOutcome.message!!.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE"))
    }

    @Test
    fun returningToForegroundBeforeConfirmUiLaunchesDoesNotPrematurelyTriggerCancelGrace() {
        val driver = FakeMonitorDriver(
            initialPkg = PackageSnapshot(isInstalled = false),
        )
        // Operation starts while off-screen (e.g., item #2 right after item #1 offscreen wrap-up)
        driver.foreground = ForegroundStateSnapshot(
            isResumed = false,
            hasWindowFocus = false,
            pauseCount = 1L,
            focusLossCount = 1L,
        )
        val monitor = PackageOperationMonitor(signalWaiter = driver.waiter)

        // User returns to manager at 500ms while ColorOS APK scan is still running for 5s before confirm dialog pops
        driver.scheduleForegroundReturn(atMs = 500L)
        driver.scheduleAt(5000L) {
            val preLaunchFg = driver.foreground
            driver.session?.notifyConfirmUiLaunched(preLaunchFg)
            driver.foreground = driver.foreground.copy(
                isResumed = false,
                hasWindowFocus = false,
                pauseCount = driver.foreground.pauseCount + 1L,
                focusLossCount = driver.foreground.focusLossCount + 1L,
            )
        }
        driver.scheduleAt(6500L) {
            driver.pkg = PackageSnapshot(isInstalled = true, lastUpdateTimeMs = 6500L, versionCode = 1L)
        }
        driver.scheduleForegroundReturn(atMs = 7000L)

        val outcome = monitor.awaitOperation(
            type = PackageOperationType.INSTALL,
            baselinePackage = driver.pkg,
            baselineForeground = driver.foreground,
            readPackageSnapshot = { driver.pkg },
            readForegroundState = { driver.foreground },
            dispatchOperation = { session ->
                driver.session = session
                true
            },
        )

        assertEquals(PackageMonitorStatus.SUCCEEDED, outcome.status)
        assertEquals(7000L, driver.waiter.nowMs())
    }

    @Test
    fun translucentDialogFocusLossBeforeMonitorWakeUsesPreLaunchSnapshotWithoutStallPenalty() {
        val driver = FakeMonitorDriver()
        val monitor = PackageOperationMonitor(signalWaiter = driver.waiter)

        // Confirm UI captures preLaunchFg, starts dialog, and onWindowFocusChanged(false) fires immediately
        // (without onPause) before the background monitor thread polls.
        driver.scheduleAt(40L) {
            val preLaunchFg = driver.foreground
            driver.foreground = driver.foreground.copy(
                isResumed = true,
                hasWindowFocus = false,
                focusLossCount = driver.foreground.focusLossCount + 1L,
            )
            driver.session?.notifyConfirmUiLaunched(preLaunchFg)
        }
        driver.scheduleForegroundReturn(atMs = 1000L)

        val outcome = monitor.awaitOperation(
            type = PackageOperationType.UNINSTALL,
            baselinePackage = driver.pkg,
            baselineForeground = driver.foreground,
            readPackageSnapshot = { driver.pkg },
            readForegroundState = { driver.foreground },
            dispatchOperation = { session ->
                driver.session = session
                true
            },
        )

        assertEquals(PackageMonitorStatus.CANCELLED, outcome.status)
        // Must expire at exact 1000ms + 2000ms = 3000ms without +2000ms stall penalty
        assertEquals(3000L, driver.waiter.nowMs())
    }

    @Test
    fun callbackFailedOffscreenWaitsUpTo8SecondsForForegroundBeforeReturning() {
        val driver = FakeMonitorDriver()
        val monitor = PackageOperationMonitor(signalWaiter = driver.waiter)

        driver.scheduleBackground(atMs = 100L)
        driver.scheduleAt(1000L) {
            driver.session?.notifyCallbackFailed("DELETE_FAILED_DEVICE_POLICY_MANAGER")
        }

        val outcome = monitor.awaitOperation(
            type = PackageOperationType.UNINSTALL,
            baselinePackage = driver.pkg,
            baselineForeground = driver.foreground,
            readPackageSnapshot = { driver.pkg },
            readForegroundState = { driver.foreground },
            dispatchOperation = { session ->
                driver.session = session
                true
            },
        )

        assertEquals(PackageMonitorStatus.FAILED, outcome.status)
        assertEquals(9000L, driver.waiter.nowMs())
    }

    @Test
    fun threadInterruptionExitsMonitorImmediatelyWithoutWaitingForTimeout() {
        val waiter = SystemMonitorSignalWaiter { System.nanoTime() / 1_000_000L }
        val monitor = PackageOperationMonitor(
            signalWaiter = waiter,
            totalTimeoutMs = 180_000L,
            pollIntervalMs = 5_000L,
        )
        val startedLatch = CountDownLatch(1)
        val outcomeRef = AtomicReference<PackageMonitorOutcome?>()
        val foreground = ForegroundStateSnapshot(
            isResumed = true,
            hasWindowFocus = true,
            pauseCount = 0L,
            focusLossCount = 0L,
        )

        val worker = Thread {
            val outcome = monitor.awaitOperation(
                type = PackageOperationType.UNINSTALL,
                baselinePackage = PackageSnapshot(isInstalled = true),
                baselineForeground = foreground,
                readPackageSnapshot = { PackageSnapshot(isInstalled = true) },
                readForegroundState = { foreground },
                dispatchOperation = {
                    startedLatch.countDown()
                    true
                },
            )
            outcomeRef.set(outcome)
        }
        val startNs = System.nanoTime()
        worker.start()
        assertTrue(startedLatch.await(2, TimeUnit.SECONDS))
        Thread.sleep(20)
        worker.interrupt()
        worker.join(2_000)

        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertEquals(PackageMonitorStatus.CANCELLED, outcomeRef.get()?.status)
        assertTrue("Expected immediate exit on interrupt, took ${elapsedMs}ms", elapsedMs < 1_000L)
    }

    @Test
    fun installCompletesAfter8SecondOffscreenWrapUpWhenUserSwitchesAway() {
        val driver = FakeMonitorDriver(
            initialPkg = PackageSnapshot(isInstalled = false),
        )
        val monitor = PackageOperationMonitor(signalWaiter = driver.waiter)

        driver.scheduleBackground(atMs = 100L)
        driver.scheduleAt(1500L) {
            driver.pkg = PackageSnapshot(isInstalled = true, lastUpdateTimeMs = 1500L, versionCode = 1L)
            driver.session?.notifyPackageUpdatedBroadcast()
        }

        val outcome = monitor.awaitOperation(
            type = PackageOperationType.INSTALL,
            baselinePackage = driver.pkg,
            baselineForeground = driver.foreground,
            readPackageSnapshot = { driver.pkg },
            readForegroundState = { driver.foreground },
            dispatchOperation = { session ->
                driver.session = session
                driver.scheduleAt(40L) { session.notifyConfirmUiLaunched() }
                true
            },
        )

        assertEquals(PackageMonitorStatus.SUCCEEDED, outcome.status)
        assertEquals(9500L, driver.waiter.nowMs())
    }

    @Test
    fun installTimesOutAt180SecondsWhenUserStaysOnSystemInstallerWithoutActing() {
        val driver = FakeMonitorDriver(
            initialPkg = PackageSnapshot(isInstalled = false),
        )
        val monitor = PackageOperationMonitor(signalWaiter = driver.waiter)

        driver.scheduleBackground(atMs = 100L)

        val outcome = monitor.awaitOperation(
            type = PackageOperationType.INSTALL,
            baselinePackage = driver.pkg,
            baselineForeground = driver.foreground,
            readPackageSnapshot = { driver.pkg },
            readForegroundState = { driver.foreground },
            dispatchOperation = { session ->
                driver.session = session
                driver.scheduleAt(40L) { session.notifyConfirmUiLaunched() }
                true
            },
        )

        assertEquals(PackageMonitorStatus.TIMED_OUT, outcome.status)
        assertEquals(180_000L, driver.waiter.nowMs())
    }

    @Test
    fun confirmUiThatNeverBackgroundsManagerStillRecoversViaStallAndGraceTimeouts() {
        val driver = FakeMonitorDriver()
        val monitor = PackageOperationMonitor(signalWaiter = driver.waiter)

        val outcome = monitor.awaitOperation(
            type = PackageOperationType.UNINSTALL,
            baselinePackage = driver.pkg,
            baselineForeground = driver.foreground,
            readPackageSnapshot = { driver.pkg },
            readForegroundState = { driver.foreground },
            dispatchOperation = { session ->
                driver.session = session
                driver.scheduleAt(50L) { session.notifyConfirmUiLaunched() }
                true
            },
        )

        assertEquals(PackageMonitorStatus.CANCELLED, outcome.status)
        // 50ms launch + 2000ms stall grace + 2000ms uninstall foreground grace = 4050ms (never 180s)
        assertEquals(4050L, driver.waiter.nowMs())
    }

    @Test
    fun systemMonitorSignalWaiterWakesUpImmediatelyOnConcurrentCallback() {
        val waiter = SystemMonitorSignalWaiter { System.nanoTime() / 1_000_000L }
        val monitor = PackageOperationMonitor(
            signalWaiter = waiter,
            totalTimeoutMs = 5_000L,
            pollIntervalMs = 2_000L,
        )
        val startedLatch = CountDownLatch(1)
        val outcomeRef = AtomicReference<PackageMonitorOutcome?>()
        val foreground = ForegroundStateSnapshot(
            isResumed = true,
            hasWindowFocus = true,
            pauseCount = 0L,
            focusLossCount = 0L,
        )
        var sessionRef: MonitorSessionControl? = null

        val worker = Thread {
            val outcome = monitor.awaitOperation(
                type = PackageOperationType.UNINSTALL,
                baselinePackage = PackageSnapshot(isInstalled = true),
                baselineForeground = foreground,
                readPackageSnapshot = { PackageSnapshot(isInstalled = true) },
                readForegroundState = { foreground },
                dispatchOperation = { session ->
                    sessionRef = session
                    startedLatch.countDown()
                    true
                },
            )
            outcomeRef.set(outcome)
        }
        val startNs = System.nanoTime()
        worker.start()
        assertTrue(startedLatch.await(2, TimeUnit.SECONDS))
        Thread.sleep(20)
        sessionRef!!.notifyCallbackCancelled("Aborted")
        worker.join(2_000)

        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertEquals(PackageMonitorStatus.CANCELLED, outcomeRef.get()?.status)
        assertTrue("Expected immediate wakeup well below 2000ms poll interval, took ${elapsedMs}ms", elapsedMs < 1_000L)
    }

    private class FakeMonitorDriver(
        initialPkg: PackageSnapshot = PackageSnapshot(isInstalled = true, lastUpdateTimeMs = 1_000L, versionCode = 1L),
    ) {
        var pkg = initialPkg
        var foreground = ForegroundStateSnapshot(
            isResumed = true,
            hasWindowFocus = true,
            pauseCount = 0L,
            focusLossCount = 0L,
        )
        var session: MonitorSessionControl? = null
        val waiter = FakeMonitorSignalWaiter()

        fun scheduleAt(timeMs: Long, action: () -> Unit) {
            waiter.scheduleAt(timeMs) {
                action()
                waiter.wakeUp()
            }
        }

        fun scheduleBackground(atMs: Long) {
            scheduleAt(atMs) {
                foreground = foreground.copy(
                    isResumed = false,
                    hasWindowFocus = false,
                    pauseCount = foreground.pauseCount + 1L,
                    focusLossCount = foreground.focusLossCount + 1L,
                )
            }
        }

        fun scheduleForegroundReturn(atMs: Long) {
            scheduleAt(atMs) {
                foreground = foreground.copy(
                    isResumed = true,
                    hasWindowFocus = true,
                )
            }
        }
    }

    private class FakeMonitorSignalWaiter : MonitorSignalWaiter {
        private data class ScheduledEvent(
            val triggerAtMs: Long,
            val seq: Long,
            val action: () -> Unit,
        ) : Comparable<ScheduledEvent> {
            override fun compareTo(other: ScheduledEvent): Int {
                val cmp = triggerAtMs.compareTo(other.triggerAtMs)
                return if (cmp != 0) cmp else seq.compareTo(other.seq)
            }
        }

        private var now = 0L
        private var nextSeq = 0L
        private var wakeupPending = false
        private val events = PriorityQueue<ScheduledEvent>()

        fun scheduleAt(timeMs: Long, action: () -> Unit) {
            events.add(ScheduledEvent(timeMs, nextSeq++, action))
        }

        override fun nowMs(): Long = now

        override fun awaitNext(maxWaitMs: Long, isWakeupPending: () -> Boolean) {
            if (wakeupPending || isWakeupPending()) {
                wakeupPending = false
                return
            }
            val targetTime = now + maxWaitMs.coerceAtLeast(0L)
            val nextEvent = events.peek()
            val advanceTo = if (nextEvent != null && nextEvent.triggerAtMs <= targetTime) {
                nextEvent.triggerAtMs
            } else {
                targetTime
            }
            if (advanceTo > now) {
                now = advanceTo
            }
            while (true) {
                val head = events.peek() ?: break
                if (head.triggerAtMs > now) break
                events.poll()?.action()
            }
            wakeupPending = false
        }

        override fun wakeUp() {
            wakeupPending = true
        }
    }
}
