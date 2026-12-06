package com.infinitecloner.manager.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.infinitecloner.core.clone.InstallMode
import com.infinitecloner.core.clone.InstallOutcome
import com.infinitecloner.core.clone.PrivilegedApkInstaller
import com.infinitecloner.core.clone.ShizukuStatus
import rikka.shizuku.Shizuku
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ShizukuApkInstaller(
    private val context: Context,
) : PrivilegedApkInstaller {

    private val lock = Any()
    private val boundService = AtomicReference<IShizukuInstallService?>(null)
    private var activeConnection: ServiceConnection? = null

    private val userServiceArgs: Shizuku.UserServiceArgs
        get() = Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShizukuInstallUserService::class.java.name),
        )
            .daemon(false)
            .processNameSuffix("shizuku_installer")
            .debuggable(false)
            .version(1)

    override fun status(): ShizukuStatus {
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!binderAlive) {
            return if (isShizukuAppInstalled()) {
                ShizukuStatus.NOT_RUNNING
            } else {
                ShizukuStatus.NOT_INSTALLED
            }
        }
        if (runCatching { Shizuku.isPreV11() }.getOrDefault(true)) {
            return ShizukuStatus.NOT_RUNNING
        }
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        return if (granted) ShizukuStatus.READY else ShizukuStatus.PERMISSION_REQUIRED
    }

    fun requestPermission(requestCode: Int) {
        if (status() == ShizukuStatus.PERMISSION_REQUIRED) {
            runCatching { Shizuku.requestPermission(requestCode) }
        }
    }

    override fun installSilently(apkFile: File, clonePackageName: String): InstallOutcome {
        if (!apkFile.isFile) {
            return InstallOutcome(
                succeeded = false,
                mode = InstallMode.SHIZUKU_SILENT,
                message = "安装包不存在：${apkFile.name}",
            )
        }
        if (status() != ShizukuStatus.READY) {
            return InstallOutcome(
                succeeded = false,
                mode = InstallMode.SHIZUKU_SILENT,
                message = "Shizuku 未激活或未授权",
                requiresFallback = true,
            )
        }

        val service = getOrBindService()
            ?: return InstallOutcome(
                succeeded = false,
                mode = InstallMode.SHIZUKU_SILENT,
                message = "Shizuku 静默安装服务连接失败",
                requiresFallback = true,
            )

        return try {
            val response = ParcelFileDescriptor.open(apkFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                service.installApkFromFd(pfd, apkFile.length(), clonePackageName)
            }
            if (response == "OK") {
                InstallOutcome(
                    succeeded = true,
                    mode = InstallMode.SHIZUKU_SILENT,
                )
            } else {
                val detail = response?.removePrefix("ERR:") ?: "静默安装失败"
                InstallOutcome(
                    succeeded = false,
                    mode = InstallMode.SHIZUKU_SILENT,
                    message = detail,
                    requiresFallback = false,
                )
            }
        } catch (err: Exception) {
            // Binder died or permission revoked mid-queue -> clear binding and signal smooth fallback
            unbindInternal()
            InstallOutcome(
                succeeded = false,
                mode = InstallMode.SHIZUKU_SILENT,
                message = "Shizuku 通道中断：${err.message ?: err.javaClass.simpleName}",
                requiresFallback = true,
            )
        }
    }

    fun release() {
        unbindInternal()
    }

    private fun getOrBindService(): IShizukuInstallService? {
        val current = boundService.get()
        if (current != null && current.asBinder().isBinderAlive) {
            return current
        }

        synchronized(lock) {
            val existing = boundService.get()
            if (existing != null && existing.asBinder().isBinderAlive) {
                return existing
            }
            unbindLocked()

            val latch = CountDownLatch(1)
            val resolved = AtomicReference<IShizukuInstallService?>(null)
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    val stub = service?.let { IShizukuInstallService.Stub.asInterface(it) }
                    boundService.set(stub)
                    resolved.set(stub)
                    latch.countDown()
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    boundService.set(null)
                }
            }
            activeConnection = conn

            val bindOk = runCatching {
                Shizuku.bindUserService(userServiceArgs, conn)
                true
            }.getOrDefault(false)
            if (!bindOk) {
                activeConnection = null
                return null
            }

            latch.await(BIND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            return resolved.get()?.takeIf { it.asBinder().isBinderAlive }
        }
    }

    private fun unbindInternal() {
        synchronized(lock) {
            unbindLocked()
        }
    }

    private fun unbindLocked() {
        val conn = activeConnection
        activeConnection = null
        boundService.set(null)
        if (conn != null) {
            runCatching { Shizuku.unbindUserService(userServiceArgs, conn, true) }
        }
    }

    @Suppress("DEPRECATION")
    private fun isShizukuAppInstalled(): Boolean {
        return runCatching {
            val pm = context.packageManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(SHIZUKU_MANAGER_PACKAGE, PackageManager.PackageInfoFlags.of(0))
            } else {
                pm.getPackageInfo(SHIZUKU_MANAGER_PACKAGE, 0)
            }
            true
        }.getOrDefault(false)
    }

    companion object {
        private const val SHIZUKU_MANAGER_PACKAGE = "moe.shizuku.privileged.api"
        private const val BIND_TIMEOUT_SECONDS = 8L
    }
}
