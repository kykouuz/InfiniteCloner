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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class ShizukuApkInstaller(
    private val context: Context,
) : PrivilegedApkInstaller {

    private val stateLock = Any()
    private val boundService = AtomicReference<IShizukuInstallService?>(null)
    private val activeConnection = AtomicReference<ServiceConnection?>(null)
    private val released = AtomicBoolean(false)

    private val userServiceArgs: Shizuku.UserServiceArgs
        get() = Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShizukuInstallUserService::class.java.name),
        )
            .daemon(false)
            .processNameSuffix("shizuku_installer")
            .debuggable(false)
            .version(2)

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
                service.installApkFromFd(pfd, apkFile.length())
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
            unbindCurrent()
            InstallOutcome(
                succeeded = false,
                mode = InstallMode.SHIZUKU_SILENT,
                message = "Shizuku 通道中断：${err.message ?: err.javaClass.simpleName}",
                requiresFallback = true,
            )
        }
    }

    override fun uninstallSilently(packageName: String): InstallOutcome {
        return runPrivilegedPackageOp(
            actionLabel = "静默卸载",
            invoke = { service -> service.uninstallPackage(packageName) },
        )
    }

    override fun clearAppDataSilently(packageName: String): InstallOutcome {
        return runPrivilegedPackageOp(
            actionLabel = "静默清空数据",
            invoke = { service -> service.clearPackageData(packageName) },
        )
    }

    private fun runPrivilegedPackageOp(
        actionLabel: String,
        invoke: (IShizukuInstallService) -> String?,
    ): InstallOutcome {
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
                message = "Shizuku ${actionLabel}服务连接失败",
                requiresFallback = true,
            )

        return try {
            val response = invoke(service)
            if (response == "OK") {
                InstallOutcome(
                    succeeded = true,
                    mode = InstallMode.SHIZUKU_SILENT,
                )
            } else {
                val detail = response?.removePrefix("ERR:") ?: "${actionLabel}失败"
                InstallOutcome(
                    succeeded = false,
                    mode = InstallMode.SHIZUKU_SILENT,
                    message = detail,
                    requiresFallback = false,
                )
            }
        } catch (err: Exception) {
            unbindCurrent()
            InstallOutcome(
                succeeded = false,
                mode = InstallMode.SHIZUKU_SILENT,
                message = "Shizuku 通道中断：${err.message ?: err.javaClass.simpleName}",
                requiresFallback = true,
            )
        }
    }

    /**
     * Non-blocking release safe to call from Activity.onDestroy() without stalling the main thread.
     */
    fun release() {
        released.set(true)
        unbindCurrent()
    }

    private fun getOrBindService(): IShizukuInstallService? {
        if (released.get()) return null
        val current = boundService.get()
        if (current != null && current.asBinder().isBinderAlive) {
            return current
        }

        val latch = CountDownLatch(1)
        val resolved = AtomicReference<IShizukuInstallService?>(null)
        lateinit var conn: ServiceConnection
        conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val stub = service?.let { IShizukuInstallService.Stub.asInterface(it) }
                if (released.get()) {
                    unbindConnection(conn)
                    latch.countDown()
                    return
                }
                synchronized(stateLock) {
                    if (activeConnection.get() === conn) {
                        boundService.set(stub)
                    }
                }
                resolved.set(stub)
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                synchronized(stateLock) {
                    if (activeConnection.get() === conn) {
                        boundService.set(null)
                    }
                }
            }
        }

        val previousConn = synchronized(stateLock) {
            val existing = boundService.get()
            if (existing != null && existing.asBinder().isBinderAlive) {
                return existing
            }
            boundService.set(null)
            activeConnection.getAndSet(conn)
        }
        if (previousConn != null) {
            unbindConnection(previousConn)
        }

        val bindOk = runCatching {
            Shizuku.bindUserService(userServiceArgs, conn)
            true
        }.getOrDefault(false)
        if (!bindOk) {
            clearIfCurrent(conn)
            return null
        }

        // Wait OUTSIDE stateLock so Activity.onDestroy() -> release() never blocks the main thread
        val connected = latch.await(BIND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        val service = resolved.get()?.takeIf { connected && !released.get() && it.asBinder().isBinderAlive }
        if (service == null) {
            clearIfCurrent(conn)
            unbindConnection(conn)
        }
        return service
    }

    private fun unbindCurrent() {
        val conn = synchronized(stateLock) {
            boundService.set(null)
            activeConnection.getAndSet(null)
        }
        if (conn != null) {
            unbindConnection(conn)
        }
    }

    private fun clearIfCurrent(conn: ServiceConnection) {
        synchronized(stateLock) {
            if (activeConnection.compareAndSet(conn, null)) {
                boundService.set(null)
            }
        }
    }

    private fun unbindConnection(conn: ServiceConnection) {
        runCatching { Shizuku.unbindUserService(userServiceArgs, conn, true) }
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
