package com.infinitecloner.manager

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.infinitecloner.core.clone.CloneCrashDiagnosticItem
import com.infinitecloner.core.clone.CloneCrashReadStatus
import com.infinitecloner.core.clone.CloneOrchestrator
import com.infinitecloner.core.clone.DiagnosticEnvironmentInfo
import com.infinitecloner.core.clone.DiagnosticsReport
import com.infinitecloner.core.clone.ShizukuStatus
import com.infinitecloner.manager.shizuku.ShizukuApkInstaller
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DiagnosticsActivity : AppCompatActivity() {

    private lateinit var shizukuInstaller: ShizukuApkInstaller
    private lateinit var orchestrator: CloneOrchestrator

    private lateinit var btnCopyDiagnostics: TextView
    private lateinit var btnDiagRefresh: TextView
    private lateinit var tvDiagStatus: TextView
    private lateinit var tvDiagEnvSummary: TextView
    private lateinit var layoutCrashCardsContainer: LinearLayout
    private lateinit var tvDiagRawPreview: TextView

    private var latestReport: DiagnosticsReport? = null
    private var loadJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_diagnostics)
        SystemBarInsetsHelper.applyLightEdgeToEdge(
            activity = this,
            topInsetTarget = findViewById(R.id.layoutDiagHeader),
            bottomInsetTargets = listOf(findViewById(R.id.layoutDiagContent)),
        )

        shizukuInstaller = ShizukuApkInstaller(this)
        orchestrator = ManagerOrchestratorFactory.create(
            context = this,
            privilegedInstaller = shizukuInstaller,
        )

        btnCopyDiagnostics = findViewById(R.id.btnCopyDiagnostics)
        btnDiagRefresh = findViewById(R.id.btnDiagRefresh)
        tvDiagStatus = findViewById(R.id.tvDiagStatus)
        tvDiagEnvSummary = findViewById(R.id.tvDiagEnvSummary)
        layoutCrashCardsContainer = findViewById(R.id.layoutCrashCardsContainer)
        tvDiagRawPreview = findViewById(R.id.tvDiagRawPreview)

        findViewById<TextView>(R.id.btnDiagBack).setOnClickListener { finish() }
        btnDiagRefresh.setOnClickListener { refreshDiagnostics() }
        btnCopyDiagnostics.setOnClickListener { copyFullDiagnosticsReport() }

        refreshDiagnostics()
    }

    override fun onDestroy() {
        loadJob?.cancel()
        shizukuInstaller.release()
        super.onDestroy()
    }

    private fun refreshDiagnostics() {
        btnCopyDiagnostics.isEnabled = false
        btnDiagRefresh.isEnabled = false
        tvDiagStatus.text = "正在扫描设备环境并读取各分身实例脱敏异常摘要…"

        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            val env = buildEnvironmentInfo()
            val report = withContext(Dispatchers.IO) {
                orchestrator.collectDiagnosticsReport(env)
            }
            if (isFinishing || isDestroyed) return@launch
            latestReport = report
            renderReport(report)
            btnCopyDiagnostics.isEnabled = true
            btnDiagRefresh.isEnabled = true
        }
    }

    private fun renderReport(report: DiagnosticsReport) {
        val shizukuText = when (report.shizukuStatus) {
            ShizukuStatus.READY -> "已激活并授权"
            ShizukuStatus.PERMISSION_REQUIRED -> "已运行但未授权"
            ShizukuStatus.NOT_RUNNING -> "未运行"
            ShizukuStatus.NOT_INSTALLED -> "未安装"
        }
        val originTag = if (report.environment.isOriginOsDevice) "（vivo OriginOS 设备）" else ""

        tvDiagStatus.text = if (report.crashCount > 0) {
            "已汇总 ${report.crashCount} 条分身脱敏崩溃摘要与运行环境信息，可直接一键复制排查"
        } else {
            "当前未检测到分身启动异常记录 · 已汇总设备环境与 ${report.totalInstalledClones} 个分身签名状态"
        }

        tvDiagEnvSummary.text = buildString {
            appendLine("管理器版本：v${report.environment.appVersionName} (${report.environment.appVersionCode})")
            appendLine("系统版本：Android ${report.environment.androidRelease} (API ${report.environment.androidSdkInt})")
            appendLine("机型与架构：${report.environment.deviceManufacturer} ${report.environment.deviceModel}$originTag · ${report.environment.supportedAbis.joinToString(", ")}")
            appendLine("Shizuku 状态：$shizukuText")
            appendLine("本机签名指纹摘要：${report.signingKeySummary.shortFingerprint}")
            append(
                "已装分身：共 ${report.totalInstalledClones} 个（签名一致 ${report.matchingSignatureCloneCount} 个，" +
                    "签名不一致 ${report.mismatchedSignatureCloneCount} 个，崩溃记录 ${report.crashCount} 条）",
            )
        }

        renderCrashCards(report.cloneDiagnostics)
        tvDiagRawPreview.text = report.copyableSanitizedText
    }

    private fun renderCrashCards(items: List<CloneCrashDiagnosticItem>) {
        layoutCrashCardsContainer.removeAllViews()
        val legacyCount = items.count { it.crashReadStatus == CloneCrashReadStatus.LEGACY_UPGRADE_REQUIRED }
        val crashed = items.filter { it.sanitizedCrashSummary != null }
        if (crashed.isEmpty()) {
            val legacyHint = if (legacyCount > 0) {
                "\n• 另有 $legacyCount 个旧版分身实例尚未开启管理器诊断读取通道，在首页执行一次无损覆盖升级后即可自动汇总其崩溃摘要。"
            } else {
                ""
            }
            val emptyView = TextView(this).apply {
                text = "当前未读取到任何分身实例的启动/运行崩溃摘要。\n" +
                    "• 若某分身遇到加固或兼容性异常，系统会自动在分身私有目录保存脱敏摘要并在此汇总。\n" +
                    "• 您仍可点击上方按钮一键复制完整环境与签名诊断信息用于排查。" +
                    legacyHint
                textSize = 12f
                setTextColor(0xFF4B5563.toInt())
                setBackgroundResource(R.drawable.bg_subtle_panel)
                val pad = dp(10)
                setPadding(pad, pad, pad, pad)
                setLineSpacing(dp(2).toFloat(), 1.0f)
            }
            layoutCrashCardsContainer.addView(emptyView)
            return
        }

        if (legacyCount > 0) {
            val legacyNotice = TextView(this).apply {
                text = "提示：有 $legacyCount 个旧版分身实例需执行无损覆盖升级后方可自动读取崩溃摘要。"
                textSize = 11f
                setTextColor(0xFF92400E.toInt())
                setBackgroundResource(R.drawable.bg_banner_amber)
                val pad = dp(8)
                setPadding(pad, pad, pad, pad)
            }
            layoutCrashCardsContainer.addView(
                legacyNotice,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(8) },
            )
        }

        val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        for (item in crashed) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_banner_danger)
                val pad = dp(10)
                setPadding(pad, pad, pad, pad)
            }

            val titleView = TextView(this).apply {
                text = "${item.cloneDisplayName}（槽位 #${item.slotNumber}）"
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(0xFF991B1B.toInt())
            }
            card.addView(titleView)

            val recordedAtText = item.crashRecordedAtEpochMs?.let { timeFormat.format(Date(it)) } ?: "未知时间"
            val metaView = TextView(this).apply {
                text = "源应用：${item.sourceDisplayName} (${item.sourcePackageName}) · 记录时间：$recordedAtText"
                textSize = 11f
                setTextColor(0xFF7F1D1D.toInt())
                setPadding(0, dp(2), 0, dp(6))
            }
            card.addView(metaView)

            val summaryView = TextView(this).apply {
                text = item.sanitizedCrashSummary
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setTextColor(0xFF1F2937.toInt())
                setBackgroundColor(0xFFFFFFFF.toInt())
                setTextIsSelectable(true)
                val pad = dp(8)
                setPadding(pad, pad, pad, pad)
            }
            card.addView(summaryView)

            val copySingleButton = Button(this, null, android.R.attr.buttonBarButtonStyle).apply {
                text = "仅复制此分身异常摘要"
                textSize = 11f
                setTextColor(0xFFB91C1C.toInt())
                setOnClickListener {
                    val textToCopy = item.sanitizedCrashSummary ?: return@setOnClickListener
                    copyToClipboard("InfiniteCloner Clone Crash", textToCopy, "已复制「${item.cloneDisplayName}」脱敏异常摘要")
                }
            }
            card.addView(copySingleButton)

            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(10)
            }
            layoutCrashCardsContainer.addView(card, lp)
        }
    }

    private fun copyFullDiagnosticsReport() {
        val report = latestReport ?: return
        copyToClipboard(
            label = "InfiniteCloner Diagnostics Summary",
            text = report.copyableSanitizedText,
            toastMessage = "已一键复制脱敏诊断摘要（不含账号密码等隐私）",
        )
    }

    private fun copyToClipboard(label: String, text: String, toastMessage: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, toastMessage, Toast.LENGTH_LONG).show()
    }

    @Suppress("DEPRECATION")
    private fun buildEnvironmentInfo(): DiagnosticEnvironmentInfo {
        val pkgInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                packageManager.getPackageInfo(packageName, 0)
            }
        }.getOrNull()

        return DiagnosticEnvironmentInfo(
            appVersionName = pkgInfo?.versionName ?: "1.0.0",
            appVersionCode = pkgInfo?.longVersionCode ?: 1L,
            androidRelease = Build.VERSION.RELEASE ?: "unknown",
            androidSdkInt = Build.VERSION.SDK_INT,
            deviceManufacturer = Build.MANUFACTURER ?: "unknown",
            deviceModel = Build.MODEL ?: "unknown",
            supportedAbis = Build.SUPPORTED_ABIS?.toList().orEmpty(),
            isOriginOsDevice = OriginOsSettingsNavigator.isVivoOriginOsDevice(),
        )
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
