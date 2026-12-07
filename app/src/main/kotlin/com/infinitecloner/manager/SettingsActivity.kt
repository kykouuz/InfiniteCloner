package com.infinitecloner.manager

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.infinitecloner.core.clone.CloneOrchestrator
import com.infinitecloner.core.clone.SigningKeyCompatibilitySummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class SettingsActivity : AppCompatActivity() {

    private lateinit var orchestrator: CloneOrchestrator

    private lateinit var tvStatusBanner: TextView
    private lateinit var tvKeyShortDigest: TextView
    private lateinit var tvKeyFingerprintFull: TextView
    private lateinit var tvKeyMeta: TextView
    private lateinit var tvKeyCompatibility: TextView
    private lateinit var btnCopyFingerprint: TextView
    private lateinit var btnExportKeyBackup: TextView
    private lateinit var btnImportKeyBackup: TextView

    private var currentSummary: SigningKeyCompatibilitySummary? = null
    private var pendingExportStagingPath: String? = null
    private var isBusy: Boolean = false
    private var loadJob: Job? = null

    private val exportDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri: Uri? ->
        val stagingFile = pendingExportStagingPath?.let(::File)
        pendingExportStagingPath = null
        if (uri == null) {
            deleteStagingFile(stagingFile)
            Toast.makeText(this, "已取消导出签名密钥备份", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        if (stagingFile == null || !stagingFile.isFile) {
            runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }
            Toast.makeText(this, "导出临时数据已失效，请重新点击导出备份", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        writeExportStagingToUri(uri, stagingFile)
    }

    private val importDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        readImportBackupFromUri(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        SystemBarInsetsHelper.applyLightEdgeToEdge(
            activity = this,
            topInsetTarget = findViewById(R.id.layoutSettingsHeader),
            bottomInsetTargets = listOf(findViewById(R.id.layoutSettingsContent)),
        )

        pendingExportStagingPath = savedInstanceState?.getString(KEY_PENDING_EXPORT_STAGING_PATH)
        orchestrator = ManagerOrchestratorFactory.create(this)

        tvStatusBanner = findViewById(R.id.tvSettingsStatusBanner)
        tvKeyShortDigest = findViewById(R.id.tvKeyShortDigest)
        tvKeyFingerprintFull = findViewById(R.id.tvKeyFingerprintFull)
        tvKeyMeta = findViewById(R.id.tvKeyMeta)
        tvKeyCompatibility = findViewById(R.id.tvKeyCompatibility)
        btnCopyFingerprint = findViewById(R.id.btnCopyFingerprint)
        btnExportKeyBackup = findViewById(R.id.btnExportKeyBackup)
        btnImportKeyBackup = findViewById(R.id.btnImportKeyBackup)

        findViewById<TextView>(R.id.btnSettingsBack).setOnClickListener { finish() }
        btnCopyFingerprint.setOnClickListener { copyCurrentFingerprint() }
        btnExportKeyBackup.setOnClickListener {
            if (!isBusy) showExportPassphraseDialog()
        }
        btnImportKeyBackup.setOnClickListener {
            if (!isBusy) importDocumentLauncher.launch(arrayOf("*/*"))
        }
        findViewById<TextView>(R.id.btnSettingsOpenDiagnostics).setOnClickListener {
            startActivity(Intent(this, DiagnosticsActivity::class.java))
        }

        loadKeyState()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingExportStagingPath?.let { outState.putString(KEY_PENDING_EXPORT_STAGING_PATH, it) }
    }

    override fun onDestroy() {
        loadJob?.cancel()
        if (isFinishing) {
            deleteStagingFile(pendingExportStagingPath?.let(::File))
            pendingExportStagingPath = null
        }
        super.onDestroy()
    }

    private fun loadKeyState(statusBanner: String? = null) {
        if (statusBanner != null) {
            tvStatusBanner.text = statusBanner
            tvStatusBanner.visibility = View.VISIBLE
        }
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            val summary = withContext(Dispatchers.IO) {
                orchestrator.inspectSigningKeyCompatibility()
            }
            if (isFinishing || isDestroyed) return@launch
            currentSummary = summary
            renderKeySummary(summary)
        }
    }

    private fun renderKeySummary(summary: SigningKeyCompatibilitySummary) {
        val key = summary.activeKey
        val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
        tvKeyShortDigest.text = "指纹摘要: ${key.shortFingerprint}"
        tvKeyFingerprintFull.text = key.formattedSha256Fingerprint
        tvKeyMeta.text =
            "证书主体: ${key.subjectDn}\n" +
                "有效期: ${dateFormat.format(Date(key.notBeforeEpochMs))} 至 ${dateFormat.format(Date(key.notAfterEpochMs))}"

        when {
            summary.totalInstalledClones == 0 -> {
                tvKeyCompatibility.setBackgroundResource(R.drawable.bg_banner_info)
                tvKeyCompatibility.setTextColor(0xFF1E3A8A.toInt())
                tvKeyCompatibility.text = "当前尚未安装分身实例；新建分身将使用本机独享签名密钥签发，建议提前导出备份。"
            }

            summary.mismatchedSignatureClonePackages.isEmpty() -> {
                tvKeyCompatibility.setBackgroundResource(R.drawable.bg_banner_success)
                tvKeyCompatibility.setTextColor(0xFF065F46.toInt())
                tvKeyCompatibility.text =
                    "签名一致：手机内全部 ${summary.totalInstalledClones} 个已装分身实例均与当前本机密钥匹配，支持免卸载无损覆盖升级与修改备注。"
            }

            else -> {
                tvKeyCompatibility.setBackgroundResource(R.drawable.bg_banner_amber)
                tvKeyCompatibility.setTextColor(0xFF92400E.toInt())
                tvKeyCompatibility.text =
                    "检测到 ${summary.mismatchedSignatureClonePackages.size}/${summary.totalInstalledClones} 个已装分身实例使用其他签名（可能重装过分身管理器）。请导入此前备份的签名密钥文件以恢复免卸载无损覆盖升级能力。"
            }
        }
    }

    private fun copyCurrentFingerprint() {
        val formatted = currentSummary?.activeKey?.formattedSha256Fingerprint ?: return
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("InfiniteCloner Signing Key SHA-256", formatted))
        Toast.makeText(this, "已复制本机签名密钥 SHA-256 指纹", Toast.LENGTH_SHORT).show()
    }

    private fun showExportPassphraseDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_key_backup_passphrase, null)
        val tvHint = view.findViewById<TextView>(R.id.tvPassphraseHint)
        val etPass = view.findViewById<EditText>(R.id.etPassphrase)
        val etConfirm = view.findViewById<EditText>(R.id.etPassphraseConfirm)
        val tvError = view.findViewById<TextView>(R.id.tvPassphraseError)

        tvHint.text = "请设置加密备份口令（至少 4 位），重装分身管理器导入恢复时需输入相同口令。"
        etConfirm.visibility = View.VISIBLE

        val dialog = AlertDialog.Builder(this)
            .setTitle("导出本机签名密钥加密备份")
            .setView(view)
            .setNegativeButton(R.string.batch_cancel_button, null)
            .setPositiveButton("下一步：选择保存位置", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pass = etPass.text?.toString().orEmpty()
                val confirm = etConfirm.text?.toString().orEmpty()
                when {
                    pass.isBlank() -> {
                        tvError.text = "请输入备份口令"
                        tvError.visibility = View.VISIBLE
                    }
                    pass.length < 4 -> {
                        tvError.text = "备份口令长度至少为 4 位"
                        tvError.visibility = View.VISIBLE
                    }
                    pass != confirm -> {
                        tvError.text = "两次输入的口令不一致，请重新核对"
                        tvError.visibility = View.VISIBLE
                    }
                    else -> {
                        dialog.dismiss()
                        prepareEncryptedExport(pass)
                    }
                }
            }
        }
        dialog.show()
    }

    private fun prepareEncryptedExport(passphrase: String) {
        setBusy(true)
        lifecycleScope.launch {
            val staged = withContext(Dispatchers.IO) {
                val exportRes = orchestrator.exportSigningKeyBackup(passphrase)
                if (!exportRes.succeeded || exportRes.backupBytes == null) {
                    return@withContext Result.failure<Pair<File, String>>(
                        IllegalStateException(exportRes.errorMessage ?: "无法生成签名密钥加密备份"),
                    )
                }
                val bytes = exportRes.backupBytes!!
                runCatching {
                    val stagingFile = File(cacheDir, "key_export_${UUID.randomUUID()}.ickb")
                    stagingFile.writeBytes(bytes)
                    stagingFile to (exportRes.suggestedFileName ?: "infinitecloner-signing-key.ickb")
                }.also {
                    bytes.fill(0)
                }
            }
            if (isFinishing || isDestroyed) {
                staged.getOrNull()?.first?.let(::deleteStagingFile)
                return@launch
            }
            setBusy(false)

            staged.onFailure { err ->
                showErrorDialog("导出备份失败", err.message ?: "无法生成签名密钥加密备份")
            }.onSuccess { (stagingFile, suggestedFileName) ->
                deleteStagingFile(pendingExportStagingPath?.let(::File))
                pendingExportStagingPath = stagingFile.absolutePath
                runCatching {
                    exportDocumentLauncher.launch(suggestedFileName)
                }.onFailure { err ->
                    deleteStagingFile(stagingFile)
                    pendingExportStagingPath = null
                    showErrorDialog("无法打开系统文件选择器", err.message ?: "请检查系统文件管理组件是否可用")
                }
            }
        }
    }

    private fun writeExportStagingToUri(uri: Uri, stagingFile: File) {
        setBusy(true)
        lifecycleScope.launch {
            val writeResult = withContext(Dispatchers.IO) {
                runCatching {
                    val out = contentResolver.openOutputStream(uri)
                        ?: error("无法打开所选目标文件进行写入")
                    out.use { dst ->
                        stagingFile.inputStream().use { src ->
                            src.copyTo(dst)
                        }
                        dst.flush()
                    }
                }.also {
                    deleteStagingFile(stagingFile)
                }
            }
            if (isFinishing || isDestroyed) return@launch
            setBusy(false)

            writeResult.onSuccess {
                val shortFp = currentSummary?.activeKey?.shortFingerprint ?: ""
                val msg = "签名密钥加密备份已成功导出保存（指纹摘要 $shortFp），请妥善保管该文件与口令。"
                tvStatusBanner.text = msg
                tvStatusBanner.visibility = View.VISIBLE
                Toast.makeText(this@SettingsActivity, "签名密钥备份导出成功", Toast.LENGTH_LONG).show()
            }.onFailure { err ->
                runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }
                showErrorDialog("保存备份文件失败", "写入所选文件时发生异常：${err.message ?: err.javaClass.simpleName}")
            }
        }
    }

    private fun readImportBackupFromUri(uri: Uri) {
        setBusy(true)
        lifecycleScope.launch {
            val readResult = withContext(Dispatchers.IO) {
                runCatching {
                    val input = contentResolver.openInputStream(uri)
                        ?: error("无法读取所选文件，请确认文件访问权限")
                    input.use { stream ->
                        val buffer = ByteArrayOutputStream()
                        val chunk = ByteArray(8 * 1024)
                        var total = 0
                        while (true) {
                            val read = stream.read(chunk)
                            if (read <= 0) break
                            total += read
                            if (total > MAX_IMPORT_BACKUP_BYTES) {
                                error("所选文件体积超过 1 MB，不是有效的 InfiniteCloner 签名密钥备份文件")
                            }
                            buffer.write(chunk, 0, read)
                        }
                        buffer.toByteArray()
                    }
                }
            }
            if (isFinishing || isDestroyed) return@launch
            setBusy(false)

            readResult.onSuccess { bytes ->
                if (bytes.isEmpty()) {
                    showErrorDialog(
                        "备份文件无效",
                        "所选备份文件为空，当前本机签名密钥未被覆盖。",
                    )
                } else {
                    showImportPassphraseDialog(bytes)
                }
            }.onFailure { err ->
                showErrorDialog(
                    "读取备份文件失败",
                    "${err.message ?: err.javaClass.simpleName}，当前本机签名密钥未被覆盖。",
                )
            }
        }
    }

    private fun showImportPassphraseDialog(backupBytes: ByteArray) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_key_backup_passphrase, null)
        val tvHint = view.findViewById<TextView>(R.id.tvPassphraseHint)
        val etPass = view.findViewById<EditText>(R.id.etPassphrase)
        val tvError = view.findViewById<TextView>(R.id.tvPassphraseError)

        tvHint.text =
            "请输入导出该备份文件时设置的口令。若口令错误或文件损坏，导入将被安全拦截且绝不会破坏当前已有的本机有效密钥。"

        var submitted = false
        val dialog = AlertDialog.Builder(this)
            .setTitle("输入口令导入恢复签名密钥")
            .setView(view)
            .setNegativeButton(R.string.batch_cancel_button, null)
            .setPositiveButton("验证并导入恢复", null)
            .create()

        dialog.setOnDismissListener {
            if (!submitted) {
                backupBytes.fill(0)
            }
        }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pass = etPass.text?.toString().orEmpty()
                if (pass.isBlank()) {
                    tvError.text = "请输入备份口令"
                    tvError.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                submitted = true
                dialog.dismiss()
                executeImportBackup(backupBytes, pass)
            }
        }
        dialog.show()
    }

    private fun executeImportBackup(backupBytes: ByteArray, passphrase: String) {
        setBusy(true)
        lifecycleScope.launch {
            val importRes = withContext(Dispatchers.IO) {
                try {
                    orchestrator.importSigningKeyBackup(backupBytes, passphrase)
                } finally {
                    backupBytes.fill(0)
                }
            }
            if (isFinishing || isDestroyed) return@launch
            setBusy(false)

            if (!importRes.succeeded) {
                showErrorDialog(
                    "导入签名密钥失败",
                    importRes.errorMessage ?: "备份文件校验未通过，当前本机签名密钥未被覆盖。",
                )
                return@launch
            }

            val shortFp = importRes.activeSha256Fingerprint.take(12).uppercase()
            val banner = if (importRes.keyChanged) {
                "签名密钥已成功导入恢复（当前指纹摘要 $shortFp）！现已恢复对既有分身实例执行免卸载无损覆盖升级与修改备注的能力。"
            } else {
                "校验通过：备份文件中的签名密钥与当前本机有效密钥完全一致（指纹摘要 $shortFp）。"
            }
            Toast.makeText(this@SettingsActivity, "签名密钥导入恢复成功", Toast.LENGTH_LONG).show()
            loadKeyState(statusBanner = banner)
        }
    }

    private fun deleteStagingFile(file: File?) {
        if (file != null && file.exists()) {
            runCatching { file.delete() }
        }
    }

    private fun setBusy(busy: Boolean) {
        isBusy = busy
        btnExportKeyBackup.isEnabled = !busy
        btnImportKeyBackup.isEnabled = !busy
        btnCopyFingerprint.isEnabled = !busy
    }

    private fun showErrorDialog(title: String, message: String) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("知道了", null)
            .show()
    }

    companion object {
        private const val MAX_IMPORT_BACKUP_BYTES = 1024 * 1024
        private const val KEY_PENDING_EXPORT_STAGING_PATH = "pending_export_staging_path"
    }
}
