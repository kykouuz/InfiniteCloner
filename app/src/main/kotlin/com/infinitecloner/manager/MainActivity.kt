package com.infinitecloner.manager

import android.content.pm.PackageManager
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.infinitecloner.core.clone.BatchCloneProgress
import com.infinitecloner.core.clone.BatchCloneRequest
import com.infinitecloner.core.clone.BatchCloneStage
import com.infinitecloner.core.clone.CloneOrchestrator
import com.infinitecloner.core.clone.IncompatibleSourceAppException
import com.infinitecloner.core.clone.InstallMode
import com.infinitecloner.core.clone.ShizukuStatus
import com.infinitecloner.core.clone.SourceAppCatalogItem
import com.infinitecloner.manager.shizuku.ShizukuApkInstaller
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var shizukuInstaller: ShizukuApkInstaller
    private lateinit var orchestrator: CloneOrchestrator

    private lateinit var tvHeaderSummary: TextView
    private lateinit var tvShizukuStatus: TextView
    private lateinit var btnAuthorizeShizuku: Button
    private lateinit var layoutBatchProgress: LinearLayout
    private lateinit var tvBatchProgressTitle: TextView
    private lateinit var pbBatchProgress: ProgressBar
    private lateinit var tvBatchProgressDetail: TextView
    private lateinit var tvStatusBar: TextView
    private lateinit var etSearch: EditText
    private lateinit var adapter: SourceAppAdapter

    private var allSourceApps: List<SourceAppCatalogItem> = emptyList()
    private var busyPackageName: String? = null

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread { updateShizukuStatusUi() }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread { updateShizukuStatusUi() }
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
                runOnUiThread {
                    updateShizukuStatusUi()
                    val msg = if (grantResult == PackageManager.PERMISSION_GRANTED) {
                        "Shizuku 授权成功，批量创建分身将自动静默完成安装"
                    } else {
                        "未授予 Shizuku 权限，批量创建时将自动回退系统安装器"
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        shizukuInstaller = ShizukuApkInstaller(this)
        orchestrator = CloneOrchestrator(
            platformGateway = AndroidPlatformGateway(this),
            storageDir = File(filesDir, "clone_store"),
            stubTemplateApkProvider = { StubTemplateExtractor.extractToPrivateStorage(this) },
            privilegedInstaller = shizukuInstaller,
        )

        tvHeaderSummary = findViewById(R.id.tvHeaderSummary)
        tvShizukuStatus = findViewById(R.id.tvShizukuStatus)
        btnAuthorizeShizuku = findViewById(R.id.btnAuthorizeShizuku)
        layoutBatchProgress = findViewById(R.id.layoutBatchProgress)
        tvBatchProgressTitle = findViewById(R.id.tvBatchProgressTitle)
        pbBatchProgress = findViewById(R.id.pbBatchProgress)
        tvBatchProgressDetail = findViewById(R.id.tvBatchProgressDetail)
        tvStatusBar = findViewById(R.id.tvStatusBar)
        etSearch = findViewById(R.id.etSearch)
        val recyclerView = findViewById<RecyclerView>(R.id.rvSourceApps)

        btnAuthorizeShizuku.setOnClickListener {
            shizukuInstaller.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
        }

        adapter = SourceAppAdapter(
            packageManager = packageManager,
            onCreateClick = ::openBatchCreateDialog,
        )
        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = adapter

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                applyFilter(s?.toString().orEmpty())
            }
        })

        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        }

        updateShizukuStatusUi()
        loadCatalogAndKeyFingerprint()
    }

    override fun onResume() {
        super.onResume()
        updateShizukuStatusUi()
    }

    override fun onDestroy() {
        runCatching {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        }
        shizukuInstaller.release()
        super.onDestroy()
    }

    private fun updateShizukuStatusUi() {
        when (orchestrator.currentShizukuStatus()) {
            ShizukuStatus.READY -> {
                tvShizukuStatus.text = "Shizuku 已激活并授权 · 批量创建分身将自动静默队列安装（全程零弹窗）"
                tvShizukuStatus.setTextColor(0xFF065F46.toInt())
                btnAuthorizeShizuku.visibility = View.GONE
            }

            ShizukuStatus.PERMISSION_REQUIRED -> {
                tvShizukuStatus.text = "Shizuku 已运行但尚未授权 · 授权可免弹窗连开，未授权将自动回退系统安装器"
                tvShizukuStatus.setTextColor(0xFF92400E.toInt())
                btnAuthorizeShizuku.visibility = View.VISIBLE
            }

            ShizukuStatus.NOT_RUNNING -> {
                tvShizukuStatus.text = "Shizuku 未启动 · 批量创建将自动平滑回退系统标准安装器"
                tvShizukuStatus.setTextColor(0xFF374151.toInt())
                btnAuthorizeShizuku.visibility = View.GONE
            }

            ShizukuStatus.NOT_INSTALLED -> {
                tvShizukuStatus.text = "未安装 Shizuku · 批量创建将自动平滑回退系统标准安装器"
                tvShizukuStatus.setTextColor(0xFF374151.toInt())
                btnAuthorizeShizuku.visibility = View.GONE
            }
        }
    }

    private fun loadCatalogAndKeyFingerprint() {
        tvStatusBar.text = "正在扫描已安装的第三方源应用并初始化本机独享签名密钥…"
        lifecycleScope.launch {
            val (fingerprint, catalog) = withContext(Dispatchers.IO) {
                val sha = orchestrator.signingCertificateSha256()
                val apps = orchestrator.listSourceApps()
                sha to apps
            }
            allSourceApps = catalog
            val incompatibleCount = catalog.count { !it.canCreateClone }
            val totalClones = catalog.sumOf { it.installedCloneCount }
            tvHeaderSummary.text =
                "本机独享签名: ${fingerprint.take(12)}… · ${catalog.size} 个源应用 · 已装 $totalClones 个分身"
            tvStatusBar.text = if (incompatibleCount > 0) {
                "已检测到 $incompatibleCount 个仅含 32 位原生库的老旧应用（已自动禁用创建）"
            } else {
                "全部 ${catalog.size} 个第三方源应用均兼容纯 64 位架构"
            }
            applyFilter(etSearch.text?.toString().orEmpty())
        }
    }

    private fun applyFilter(query: String) {
        val trimmed = query.trim().lowercase()
        val filtered = if (trimmed.isEmpty()) {
            allSourceApps
        } else {
            allSourceApps.filter {
                it.displayName.lowercase().contains(trimmed) ||
                    it.packageName.lowercase().contains(trimmed)
            }
        }
        adapter.submit(filtered, busyPackageName)
        if (trimmed.isNotEmpty() && busyPackageName == null) {
            tvStatusBar.text = if (filtered.isEmpty()) {
                "未找到匹配「${query.trim()}」的已安装第三方源应用"
            } else {
                "共筛选出 ${filtered.size} 个匹配「${query.trim()}」的源应用"
            }
        }
    }

    private fun openBatchCreateDialog(item: SourceAppCatalogItem) {
        if (!item.canCreateClone || busyPackageName != null) return

        lifecycleScope.launch {
            val occupiedSlots = withContext(Dispatchers.IO) {
                orchestrator.findOccupiedSlots(item.packageName)
            }
            if (isFinishing || isDestroyed) return@launch

            val dialogView = LayoutInflater.from(this@MainActivity)
                .inflate(R.layout.dialog_batch_clone, null)
            val ivIcon = dialogView.findViewById<ImageView>(R.id.ivDialogAppIcon)
            val tvName = dialogView.findViewById<TextView>(R.id.tvDialogAppName)
            val tvPkg = dialogView.findViewById<TextView>(R.id.tvDialogPackageName)
            val tvInstallMode = dialogView.findViewById<TextView>(R.id.tvDialogInstallMode)
            val etCount = dialogView.findViewById<EditText>(R.id.etCloneCount)
            val tvSlotPreview = dialogView.findViewById<TextView>(R.id.tvSlotPreview)
            val etRemark = dialogView.findViewById<EditText>(R.id.etCustomRemark)
            val tvTitlePreview = dialogView.findViewById<TextView>(R.id.tvTitlePreview)

            ivIcon.setImageDrawable(runCatching { packageManager.getApplicationIcon(item.packageName) }.getOrNull())
            tvName.text = item.displayName
            tvPkg.text = "${item.packageName} · v${item.versionName}"

            val installMode = orchestrator.currentInstallMode()
            tvInstallMode.text = if (installMode == InstallMode.SHIZUKU_SILENT) {
                "当前安装模式：Shizuku 静默安装队列（全程自动完成，零确认弹窗）"
            } else {
                "当前安装模式：系统标准安装器回退模式（将按序逐个弹出系统确认安装）"
            }

            fun previewSlots(count: Int): List<Int> {
                val previewLimit = count.coerceAtMost(6)
                val slots = ArrayList<Int>(previewLimit)
                var candidate = 1
                while (slots.size < previewLimit) {
                    if (candidate !in occupiedSlots) slots += candidate
                    candidate++
                }
                return slots
            }

            fun refreshPreviews() {
                val parsedCount = etCount.text?.toString()?.trim()?.toIntOrNull()
                if (parsedCount == null || parsedCount < 1) {
                    tvSlotPreview.text = "请输入大于等于 1 的正整数"
                    tvTitlePreview.text = ""
                    return
                }
                val preview = previewSlots(parsedCount)
                val suffix = if (parsedCount > preview.size) " 等共 $parsedCount 个" else ""
                val occupiedHint = if (occupiedSlots.isNotEmpty()) {
                    "（已自动跳过占用槽位 ${occupiedSlots.sorted().joinToString("、") { "#$it" }}）"
                } else {
                    ""
                }
                tvSlotPreview.text = "将分配分身槽位：${preview.joinToString("、") { "#$it" }}$suffix$occupiedHint"

                val remarkText = etRemark.text?.toString().orEmpty()
                val titleSamples = preview.take(3).map { slot ->
                    CloneOrchestrator.formatCloneDisplayName(
                        sourceDisplayName = item.displayName,
                        slotNumber = slot,
                        batchCount = parsedCount,
                        sharedRemark = remarkText,
                    )
                }
                val titleSuffix = if (parsedCount > titleSamples.size) " …" else ""
                tvTitlePreview.text = "桌面标题预览：${titleSamples.joinToString("、")}$titleSuffix"
            }

            val watcher = object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) = refreshPreviews()
            }
            etCount.addTextChangedListener(watcher)
            etRemark.addTextChangedListener(watcher)

            dialogView.findViewById<Button>(R.id.btnPreset1).setOnClickListener { etCount.setText("1") }
            dialogView.findViewById<Button>(R.id.btnPreset3).setOnClickListener { etCount.setText("3") }
            dialogView.findViewById<Button>(R.id.btnPreset5).setOnClickListener { etCount.setText("5") }
            dialogView.findViewById<Button>(R.id.btnPreset10).setOnClickListener { etCount.setText("10") }

            refreshPreviews()

            val dialog = AlertDialog.Builder(this@MainActivity)
                .setTitle("批量创建分身实例")
                .setView(dialogView)
                .setNegativeButton(R.string.batch_cancel_button, null)
                .setPositiveButton(R.string.batch_confirm_button, null)
                .create()

            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val count = etCount.text?.toString()?.trim()?.toIntOrNull()
                    if (count == null || count < 1) {
                        etCount.error = "请输入大于等于 1 的正整数"
                        return@setOnClickListener
                    }
                    val remark = etRemark.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                    dialog.dismiss()
                    startBatchCreation(item, count, remark)
                }
            }
            dialog.show()
        }
    }

    private fun startBatchCreation(
        item: SourceAppCatalogItem,
        count: Int,
        remark: String?,
    ) {
        if (busyPackageName != null) return
        busyPackageName = item.packageName
        applyFilter(etSearch.text?.toString().orEmpty())

        layoutBatchProgress.visibility = View.VISIBLE
        pbBatchProgress.max = count * 100
        pbBatchProgress.progress = 0
        tvBatchProgressTitle.text = "正在为「${item.displayName}」批量创建 $count 个分身实例…"
        tvBatchProgressDetail.text = "正在分配递增分身槽位并准备桌面角标图标…"
        tvStatusBar.text = tvBatchProgressTitle.text

        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    orchestrator.createClonesBatch(
                        request = BatchCloneRequest(
                            sourcePackageName = item.packageName,
                            count = count,
                            remark = remark,
                        ),
                        onProgress = { progress ->
                            runOnUiThread { renderBatchProgress(item.displayName, progress) }
                        },
                    )
                }
            }

            busyPackageName = null
            layoutBatchProgress.visibility = View.GONE
            updateShizukuStatusUi()

            outcome.onSuccess { batch ->
                val modeDesc = if (batch.installModeUsed == InstallMode.SHIZUKU_SILENT) {
                    "Shizuku 静默队列"
                } else {
                    "系统安装器回退"
                }
                val summary = if (batch.failedCount == 0) {
                    "已完成 ${batch.succeededCount}/${batch.requestedCount} 个「${item.displayName}」分身创建（$modeDesc，槽位 ${batch.allocatedSlots.joinToString("、") { "#$it" }}）"
                } else {
                    "「${item.displayName}」批量完成：成功 ${batch.succeededCount} 个，未完成 ${batch.failedCount} 个（$modeDesc）"
                }
                tvStatusBar.text = summary
                Toast.makeText(this@MainActivity, summary, Toast.LENGTH_LONG).show()
                loadCatalogAndKeyFingerprint()
            }.onFailure { err ->
                val msg = when (err) {
                    is IncompatibleSourceAppException -> err.message ?: "该源应用架构不兼容"
                    else -> "批量创建分身失败：${err.message ?: err.javaClass.simpleName}"
                }
                tvStatusBar.text = msg
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                applyFilter(etSearch.text?.toString().orEmpty())
            }
        }
    }

    private fun renderBatchProgress(sourceDisplayName: String, progress: BatchCloneProgress) {
        val modeTag = if (progress.installMode == InstallMode.SHIZUKU_SILENT) "Shizuku 静默" else "系统安装器"
        val stageWeight = when (progress.stage) {
            BatchCloneStage.BUILDING_APK -> 30
            BatchCloneStage.INSTALLING -> 65
            BatchCloneStage.COMPLETED_ITEM, BatchCloneStage.FAILED_ITEM -> 100
        }
        val overallProgress = ((progress.currentIndex - 1) * 100 + stageWeight).coerceIn(0, progress.totalCount * 100)
        pbBatchProgress.max = progress.totalCount * 100
        pbBatchProgress.progress = overallProgress
        tvBatchProgressTitle.text =
            "批量创建「$sourceDisplayName」(${progress.currentIndex}/${progress.totalCount}) · $modeTag"
        tvBatchProgressDetail.text = progress.message
        tvStatusBar.text = progress.message
    }

    private class SourceAppAdapter(
        private val packageManager: PackageManager,
        private val onCreateClick: (SourceAppCatalogItem) -> Unit,
    ) : RecyclerView.Adapter<SourceAppAdapter.ViewHolder>() {

        private var items: List<SourceAppCatalogItem> = emptyList()
        private var busyPackage: String? = null

        fun submit(newItems: List<SourceAppCatalogItem>, busyPackageName: String?) {
            items = newItems
            busyPackage = busyPackageName
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_source_app, parent, false)
            return ViewHolder(view)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            holder.tvAppName.text = item.displayName
            val splitTag = if (item.splitApkCount > 0) " · Split(${item.splitApkCount + 1})" else ""
            holder.tvPackageInfo.text = "${item.packageName} · v${item.versionName}$splitTag"

            val icon = runCatching { packageManager.getApplicationIcon(item.packageName) }.getOrNull()
            holder.ivAppIcon.setImageDrawable(icon)

            if (item.installedCloneCount > 0) {
                holder.tvInstalledClonesBadge.visibility = View.VISIBLE
                holder.tvInstalledClonesBadge.text = "已装 ${item.installedCloneCount} 个分身"
            } else {
                holder.tvInstalledClonesBadge.visibility = View.GONE
            }

            if (item.canCreateClone) {
                holder.tvWarning.visibility = View.GONE
                val isBusy = busyPackage == item.packageName
                holder.btnCreate.isEnabled = busyPackage == null
                holder.btnCreate.text = if (isBusy) "批量构建中…" else "批量创建"
                holder.btnCreate.setOnClickListener { onCreateClick(item) }
            } else {
                holder.tvWarning.visibility = View.VISIBLE
                holder.tvWarning.text = item.incompatibilityReason ?: "仅含 32 位原生库，纯 64 位设备不支持"
                holder.btnCreate.isEnabled = false
                holder.btnCreate.text = "不支持"
                holder.btnCreate.setOnClickListener(null)
            }
        }

        class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val ivAppIcon: ImageView = view.findViewById(R.id.ivAppIcon)
            val tvAppName: TextView = view.findViewById(R.id.tvAppName)
            val tvPackageInfo: TextView = view.findViewById(R.id.tvPackageInfo)
            val tvInstalledClonesBadge: TextView = view.findViewById(R.id.tvInstalledClonesBadge)
            val tvWarning: TextView = view.findViewById(R.id.tvCompatibilityWarning)
            val btnCreate: Button = view.findViewById(R.id.btnCreateClone)
        }
    }

    companion object {
        private const val SHIZUKU_PERMISSION_REQUEST_CODE = 1005
    }
}
