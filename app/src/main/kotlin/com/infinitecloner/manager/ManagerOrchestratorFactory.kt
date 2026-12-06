package com.infinitecloner.manager

import android.content.Context
import com.infinitecloner.core.clone.CloneOrchestrator
import com.infinitecloner.core.clone.PrivilegedApkInstaller
import java.io.File

internal object ManagerOrchestratorFactory {
    private const val CLONE_STORE_DIR = "clone_store"

    fun create(
        context: Context,
        privilegedInstaller: PrivilegedApkInstaller? = null,
    ): CloneOrchestrator {
        return CloneOrchestrator(
            platformGateway = AndroidPlatformGateway(context),
            storageDir = File(context.filesDir, CLONE_STORE_DIR),
            stubTemplateApkProvider = { StubTemplateExtractor.extractToPrivateStorage(context) },
            privilegedInstaller = privilegedInstaller,
        )
    }
}
