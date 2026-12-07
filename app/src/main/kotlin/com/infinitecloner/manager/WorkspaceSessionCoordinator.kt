package com.infinitecloner.manager

import com.infinitecloner.core.clone.CloneOrchestrator
import com.infinitecloner.core.clone.ManagerWorkspaceSnapshot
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
        val sourcePackageName: String,
        val sourceDisplayName: String,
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

internal data class OperationRefreshOutcome<T>(
    val result: Result<T>,
    val refreshedSnapshot: ManagerWorkspaceSnapshot?,
)

/**
 * Coordinates workspace snapshot cold-start cache reads, live device refreshes,
 * stale-entry click verification, and post-operation cache synchronization.
 */
internal class WorkspaceSessionCoordinator(
    private val readCachedSnapshot: () -> ManagerWorkspaceSnapshot?,
    private val refreshLiveSnapshot: () -> ManagerWorkspaceSnapshot,
    private val checkPackageInstalled: (String) -> Boolean,
) {
    fun loadCachedSnapshot(): ManagerWorkspaceSnapshot? =
        runCatching { readCachedSnapshot() }.getOrNull()

    fun refreshWorkspace(): ManagerWorkspaceSnapshot =
        refreshLiveSnapshot()

    fun verifyPackagePresenceOrRefresh(
        requirement: PackagePresenceRequirement,
    ): PackagePresenceResult {
        val missingName = findMissingDisplayName(requirement) ?: return PackagePresenceResult.Present
        val refreshed = refreshLiveSnapshot()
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
        return finishOperationWithRefresh(opResult)
    }

    @PublishedApi
    internal fun <T> finishOperationWithRefresh(opResult: Result<T>): OperationRefreshOutcome<T> {
        val refreshed = runCatching { refreshLiveSnapshot() }.getOrNull()
        return OperationRefreshOutcome(
            result = opResult,
            refreshedSnapshot = refreshed,
        )
    }

    private fun findMissingDisplayName(requirement: PackagePresenceRequirement): String? {
        return when (requirement) {
            is PackagePresenceRequirement.AllRequired ->
                requirement.packages.firstOrNull { !checkPackageInstalled(it.packageName) }?.displayName

            is PackagePresenceRequirement.GroupAction -> {
                if (requirement.requireSourceInstalled && !checkPackageInstalled(requirement.sourcePackageName)) {
                    requirement.sourceDisplayName
                } else if (requirement.clonePackageNames.none { checkPackageInstalled(it) }) {
                    "${requirement.sourceDisplayName}的分身实例"
                } else {
                    null
                }
            }
        }
    }

    companion object {
        fun forOrchestrator(orchestrator: CloneOrchestrator): WorkspaceSessionCoordinator =
            WorkspaceSessionCoordinator(
                readCachedSnapshot = orchestrator::loadCachedWorkspaceSnapshot,
                refreshLiveSnapshot = orchestrator::loadWorkspaceSnapshot,
                checkPackageInstalled = orchestrator::isPackageInstalled,
            )
    }
}
