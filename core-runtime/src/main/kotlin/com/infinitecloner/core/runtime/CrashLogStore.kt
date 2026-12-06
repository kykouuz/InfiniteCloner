package com.infinitecloner.core.runtime

import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class CrashRecord(
    val logFile: File,
    val sanitizedSummary: String,
)

data class CrashSummarySnapshot(
    val sanitizedSummary: String,
    val recordedAtEpochMs: Long,
)

internal object CrashLogStore {
    private const val CRASH_DIR_NAME = "crash_logs"
    private const val LATEST_FILE_NAME = "latest_crash.txt"
    private const val MAX_HISTORY_FILES = 10
    private const val MAX_SUMMARY_CHARS = 16_384

    private const val SENSITIVE_KEY_PATTERN =
        "password|passwd|pwd|token|access_token|accessToken|refresh_token|refreshToken|" +
            "id_token|idToken|auth_token|authToken|secret|cookie|session|session_id|sessionId|" +
            "authorization|oaid|vaid|aaid|imei|imsi|android_id|androidId|" +
            "account|username|user_name|userName|user_id|userId|login_id|loginId|student_id|studentId"

    private val BEARER_REGEX = Regex("(?i)(Bearer\\s+)[A-Za-z0-9._~+/=-]+")
    private val BASIC_AUTH_REGEX = Regex("(?i)(Basic\\s+)[A-Za-z0-9+/=]{6,}")
    private val JWT_REGEX = Regex("eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}")
    private val JSON_SECRET_REGEX = Regex(
        "(?i)(\"(?:$SENSITIVE_KEY_PATTERN)\"\\s*:\\s*\")(?:\\\\.|[^\"\\\\])*(\")",
    )
    private val QUOTED_KEY_VALUE_SECRET_REGEX = Regex(
        "(?i)\\b($SENSITIVE_KEY_PATTERN)\\s*([=:])\\s*(?:\"((?:\\\\.|[^\"\\\\])*)\"|'((?:\\\\.|[^'\\\\])*)')",
    )
    private val KEY_VALUE_SECRET_REGEX = Regex(
        "(?i)\\b($SENSITIVE_KEY_PATTERN)\\s*([=:])\\s*[^\\s,;\"'&]+",
    )
    private val EMAIL_REGEX = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val CN_PHONE_REGEX = Regex("(?<!\\d)1[3-9]\\d{9}(?!\\d)")

    fun record(
        privateStorageDir: File,
        threadName: String,
        throwable: Throwable,
        clonePackageName: String,
        targetPackageName: String?,
        timestampMs: Long = System.currentTimeMillis(),
    ): CrashRecord {
        val crashDir = File(privateStorageDir, CRASH_DIR_NAME).apply { mkdirs() }
        val stackWriter = StringWriter()
        throwable.printStackTrace(PrintWriter(stackWriter))

        val formattedTime = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(timestampMs))

        val rawReport = buildString {
            appendLine("=== InfiniteCloner Crash Summary ===")
            appendLine("timeUtc=$formattedTime")
            appendLine("clonePackage=$clonePackageName")
            if (!targetPackageName.isNullOrBlank()) {
                appendLine("targetPackage=$targetPackageName")
            }
            appendLine("thread=$threadName")
            appendLine("exception=${throwable.javaClass.name}: ${throwable.message.orEmpty()}")
            appendLine("--- Stacktrace ---")
            append(stackWriter.toString())
        }

        val sanitized = sanitize(rawReport).take(MAX_SUMMARY_CHARS)
        val latestFile = File(crashDir, LATEST_FILE_NAME)
        latestFile.writeText(sanitized, Charsets.UTF_8)

        val historyFile = File(crashDir, "crash_$timestampMs.txt")
        historyFile.writeText(sanitized, Charsets.UTF_8)
        pruneOldHistoryFiles(crashDir)

        return CrashRecord(logFile = latestFile, sanitizedSummary = sanitized)
    }

    fun readLatest(privateStorageDir: File): String? {
        return readLatestSnapshot(privateStorageDir)?.sanitizedSummary
    }

    fun readLatestSnapshot(privateStorageDir: File): CrashSummarySnapshot? {
        val latestFile = File(File(privateStorageDir, CRASH_DIR_NAME), LATEST_FILE_NAME)
        if (!latestFile.isFile) return null
        val content = latestFile.readText(Charsets.UTF_8)
        return CrashSummarySnapshot(
            sanitizedSummary = sanitize(content).take(MAX_SUMMARY_CHARS),
            recordedAtEpochMs = latestFile.lastModified().coerceAtLeast(1L),
        )
    }

    internal fun sanitize(raw: String): String {
        var result = raw
        result = BEARER_REGEX.replace(result, "$1[REDACTED]")
        result = BASIC_AUTH_REGEX.replace(result, "$1[REDACTED]")
        result = JWT_REGEX.replace(result, "[REDACTED_JWT]")
        result = JSON_SECRET_REGEX.replace(result, "$1[REDACTED]$2")
        result = QUOTED_KEY_VALUE_SECRET_REGEX.replace(result, "$1$2\"[REDACTED]\"")
        result = KEY_VALUE_SECRET_REGEX.replace(result, "$1$2[REDACTED]")
        result = EMAIL_REGEX.replace(result, "[REDACTED_EMAIL]")
        result = CN_PHONE_REGEX.replace(result, "[REDACTED_PHONE]")
        return result
    }

    private fun pruneOldHistoryFiles(crashDir: File) {
        val historyFiles = crashDir.listFiles { file ->
            file.isFile && file.name.startsWith("crash_") && file.name.endsWith(".txt")
        }?.sortedByDescending { it.lastModified() } ?: return

        if (historyFiles.size > MAX_HISTORY_FILES) {
            historyFiles.drop(MAX_HISTORY_FILES).forEach { it.delete() }
        }
    }
}
