package com.infinitecloner.manager.shizuku

import android.os.ParcelFileDescriptor
import java.io.BufferedReader
import java.io.FileInputStream
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Runs inside Shizuku's privileged shell/root UserService process.
 * Accepts an open read-only ParcelFileDescriptor so APK bytes stream directly over stdin to
 * `cmd package install -r -S <size>` without touching /data/local/tmp or app-private paths.
 */
class ShizukuInstallUserService : IShizukuInstallService.Stub() {

    override fun installApkFromFd(
        apkFd: ParcelFileDescriptor?,
        apkSize: Long,
    ): String {
        if (apkFd == null || apkSize <= 0L) {
            return "ERR:-1:无效的安装包文件句柄"
        }

        return apkFd.use { pfd ->
            runCatching {
                runStreamingInstall(listOf("cmd", "package", "install", "-r", "-S", apkSize.toString()), pfd)
            }.getOrElse { err ->
                "ERR:-1:${err.message ?: err.javaClass.simpleName}"
            }
        }
    }

    private fun runStreamingInstall(command: List<String>, pfd: ParcelFileDescriptor): String {
        val process = ProcessBuilder(command)
            .redirectErrorStream(true)
            .start()

        val outputBuffer = StringBuffer()
        val outputReaderThread = Thread {
            runCatching {
                BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        if (outputBuffer.isNotEmpty()) outputBuffer.append('\n')
                        outputBuffer.append(line)
                        line = reader.readLine()
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        try {
            // Read directly from FileDescriptor without AutoCloseInputStream so outer apkFd.use owns closing once
            val input = FileInputStream(pfd.fileDescriptor)
            process.outputStream.use { stdin ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    stdin.write(buffer, 0, read)
                }
                stdin.flush()
            }
        } catch (ioe: Exception) {
            process.destroy()
            outputReaderThread.join(1_000)
            return "ERR:-1:写入安装流失败：${ioe.message} $outputBuffer"
        }

        val finished = process.waitFor(INSTALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            return "ERR:-2:静默安装超时"
        }
        outputReaderThread.join(2_000)

        val exitCode = process.exitValue()
        val output = outputBuffer.toString().trim()
        return if (exitCode == 0 && output.contains("Success", ignoreCase = true)) {
            "OK"
        } else {
            "ERR:$exitCode:${output.ifEmpty { "PackageManager 返回错误码 $exitCode" }}"
        }
    }

    override fun destroy() {
        exitProcess(0)
    }

    companion object {
        private const val INSTALL_TIMEOUT_SECONDS = 120L
    }
}
