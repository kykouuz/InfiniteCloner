package com.infinitecloner.manager

import android.content.Intent
import android.os.SystemClock
import com.infinitecloner.core.clone.CloneOrchestrator
import com.infinitecloner.core.clone.ManagerWorkspaceSnapshot
import com.infinitecloner.core.clone.WorkspaceSyncOutcomeKind
import com.infinitecloner.core.clone.WorkspaceSyncResult
import kotlinx.coroutines.CancellationException

internal data class RequiredPackage(
    val packageName: String,
    val displayName: String,
)

internal sealed class PackagePresenceRequirement {
    data class AllRequired(
        val packages: List<RequiredPackage>,
    ) : PackagePresenceRequirement()

    data class GroupAction(
        val source: RequiredPackage,
        val requireSourceInstalled: Boolean,
        val clonePackageNames: List<String>,
    ) : PackagePresenceRequirement()
}

internal sealed class PackagePresenceResult {
    data object Present : PackagePresenceResult()
    data class MissingAndRefreshed(
        val missingDisplayName: String,
        val refreshedSnapshot: ManagerWorkspaceSnapshot,
    ) : PackagePresenceResult()
}

internal data class WorkspaceLoadResult(
    val snapshot: ManagerWorkspaceSnapshot,
    val fromCache: Boolean,
)

internal data class OperationRefreshOutcome<T>(
    val result: Result<T>,
    val refreshedSnapshot: ManagerWorkspaceSnapshot?,
)

/**
 * Coordinates cache-first workspace startup, background lightweight fingerprint sync,
 * package-broadcast-aware foreground throttling, manual full refresh, stale-entry click
 * verification, and post-operation cache synchronization.
 */
internal class WorkspaceSessionCoordinator(
    private val readCachedSnapshot: () -> ManagerWorkspaceSnapshot?,
    @PublishedApi internal val refreshLiveSnapshot: () -> ManagerWorkspaceSnapshot,
    private val syncIncrementalSnapshot: () -> WorkspaceSyncResult = {
        WorkspaceSyncResult(
            snapshot = refreshLiveSnapshot(),
            outcome = WorkspaceSyncOutcomeKind.FULL_REBUILT,
        )
    },
    private val checkPackageInstalled: (String) -> Boolean,
    private val readCurrentSigningFingerprint: () -> String? = { null },
    private val nowElapsedMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val foregroundThrottleMs: Long = DEFAULT_FOREGROUND_THROTTLE_MS,
) {
    private val syncLock = Any()
    private var changeSequence: Long = 0L
    private var lastSyncedSequence: Long = 0L
    private var lastSyncElapsedMs: Long? = null
    private var lastSyncedSigningFingerprint: String? = null
    private var hasCompletedInitialSync: Boolean = false

    fun onPackageChangedBroadcast(action: String?, packageName: String?): Boolean {
        if (action !in PACKAGE_CHANGE_ACTIONS) return false
        if (packageName.isNullOrBlank() || packageName == CloneOrchestrator.MANAGER_PACKAGE_NAME) return false
        synchronized(syncLock) {
            changeSequence++
        }
        return true
    }

    fun hasPendingPackageChanges(): Boolean = synchronized(syncLock) {
        changeSequence > lastSyncedSequence
    }

    fun shouldSyncOnForegroundReturn(): Boolean = synchronized(syncLock) {
        if (!hasCompletedInitialSync) return false
        if (changeSequence > lastSyncedSequence) return true
        val currentFp = runCatching { readCurrentSigningFingerprint() }.getOrNull()
        if (currentFp != null && currentFp != lastSyncedSigningFingerprint) return true
        val lastSync = lastSyncElapsedMs ?: return true
        (nowElapsedMs() - lastSync) >= foregroundThrottleMs
    }

    fun loadInitial(onBeforeLiveScan: () -> Unit = {}): WorkspaceLoadResult {
        val targetSeq = captureChangeSequence()
        val cached = runCatching { readCachedSnapshot() }.getOrNull()
        if (cached != null) {
            synchronized(syncLock) {
                lastSyncedSigningFingerprint = cached.signingCertificateSha256
                hasCompletedInitialSync = true
            }
            return WorkspaceLoadResult(snapshot = cached, fromCache = true)
        }
        onBeforeLiveScan()
        val live = refreshLiveSnapshot()
        recordSyncCompleted(targetSeq, live)
        return WorkspaceLoadResult(snapshot = live, fromCache = false)
    }

    fun syncAfterColdStartOrForeground(): WorkspaceSyncResult {
        val targetSeq = captureChangeSequence()
        val result = syncIncrementalSnapshot()
        recordSyncCompleted(targetSeq, result.snapshot)
        return result
    }

    fun forceFullRefresh(): ManagerWorkspaceSnapshot {
        val targetSeq = captureChangeSequence()
        val snapshot = refreshLiveSnapshot()
        recordSyncCompleted(targetSeq, snapshot)
        return snapshot
    }

    fun verifyPackagePresenceOrRefresh(
        requirement: PackagePresenceRequirement,
    ): PackagePresenceResult {
        val missingName = findMissingDisplayName(requirement) ?: return PackagePresenceResult.Present
        val refreshed = forceFullRefresh()
        return PackagePresenceResult.MissingAndRefreshed(
            missingDisplayName = missingName,
            refreshedSnapshot = refreshed,
        )
    }

    inline fun <T> executeOperationAndRefresh(
        operation: () -> T,
    ): OperationRefreshOutcome<T> {
        val opResult = try {
            Result.success(operation())
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            Result.failure(err)
        }
        val targetSeq = captureChangeSequence()
        val refreshed = runCatching { refreshLiveSnapshot() }.getOrNull()
        if (refreshed != null) {
            recordSyncCompleted(targetSeq, refreshed)
        }
        return OperationRefreshOutcome(
            result = opResult,
            refreshedSnapshot = refreshed,
        )
    }

    @PublishedApi
    internal fun captureChangeSequence(): Long = synchronized(syncLock) { changeSequence }

    @PublishedApi
    internal fun recordSyncCompleted(targetSeq: Long, snapshot: ManagerWorkspaceSnapshot) {
        val now = nowElapsedMs()
        synchronized(syncLock) {
            if (targetSeq > lastSyncedSequence) {
                lastSyncedSequence = targetSeq
            }
            lastSyncElapsedMs = now
            lastSyncedSigningFingerprint = snapshot.signingCertificateSha256
            hasCompletedInitialSync = true
        }
    }

    private fun findMissingDisplayName(requirement: PackagePresenceRequirement): String? {
        return when (requirement) {
            is PackagePresenceRequirement.AllRequired ->
                requirement.packages.firstOrNull { !checkPackageInstalled(it.packageName) }?.displayName

            is PackagePresenceRequirement.GroupAction -> {
                if (requirement.requireSourceInstalled && !checkPackageInstalled(requirement.source.packageName)) {
                    requirement.source.displayName
                } else if (requirement.clonePackageNames.none { checkPackageInstalled(it) }) {
                    "${requirement.source.displayName}的分身实例"
                } else {
                    null
                }
            }
        }
    }

    companion object {
        const val DEFAULT_FOREGROUND_THROTTLE_MS = 30_000L

        private val PACKAGE_CHANGE_ACTIONS = setOf(
            Intent.ACTION_PACKAGE_ADDED,
            Intent.ACTION_PACKAGE_REMOVED,
            Intent.ACTION_PACKAGE_REPLACED,
            Intent.ACTION_PACKAGE_FULLY_REMOVED,
        )

        fun forOrchestrator(orchestrator: CloneOrchestrator): WorkspaceSessionCoordinator =
            WorkspaceSessionCoordinator(
                readCachedSnapshot = orchestrator::loadCachedWorkspaceSnapshot,
                refreshLiveSnapshot = orchestrator::loadWorkspaceSnapshot,
                syncIncrementalSnapshot = orchestrator::syncWorkspaceIncrementally,
                checkPackageInstalled = orchestrator::isPackageInstalled,
                readCurrentSigningFingerprint = orchestrator::signingCertificateSha256,
                nowElapsedMs = SystemClock::elapsedRealtime,
            )
    }
}
