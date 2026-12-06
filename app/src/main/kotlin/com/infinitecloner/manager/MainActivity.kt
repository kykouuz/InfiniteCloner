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
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.infinitecloner.core.clone.CloneOrchestrator
import com.infinitecloner.core.clone.IncompatibleSourceAppException
import com.infinitecloner.core.clone.SourceAppCatalogItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var orchestrator: CloneOrchestrator
    private lateinit var tvHeaderSummary: TextView
    private lateinit var tvStatusBar: TextView
    private lateinit var etSearch: EditText
    private lateinit var adapter: SourceAppAdapter

    private var allSourceApps: List<SourceAppCatalogItem> = emptyList()
    private var busyPackageName: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        orchestrator = CloneOrchestrator(
            platformGateway = AndroidPlatformGateway(this),
            storageDir = File(filesDir, "clone_store"),
            stubTemplateApkProvider = { StubTemplateExtractor.extractToPrivateStorage(this) },
        )

        tvHeaderSummary = findViewById(R.id.tvHeaderSummary)
        tvStatusBar = findViewById(R.id.tvStatusBar)
        etSearch = findViewById(R.id.etSearch)
        val recyclerView = findViewById<RecyclerView>(R.id.rvSourceApps)

        adapter = SourceAppAdapter(
            packageManager = packageManager,
            onCreateClick = ::onCreateCloneClicked,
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

        loadCatalogAndKeyFingerprint()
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
            tvHeaderSummary.text = "本机独享签名: ${fingerprint.take(12)}… · 共 ${catalog.size} 个第三方源应用"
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
    }

    private fun onCreateCloneClicked(item: SourceAppCatalogItem) {
        if (!item.canCreateClone || busyPackageName != null) return
        busyPackageName = item.packageName
        applyFilter(etSearch.text?.toString().orEmpty())
        tvStatusBar.text = "正在为「${item.displayName}」构建分身槽位 #1 安装包…"

        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    orchestrator.createClone(sourcePackageName = item.packageName, slotNumber = 1)
                }
            }
            busyPackageName = null
            applyFilter(etSearch.text?.toString().orEmpty())

            outcome.onSuccess { result ->
                val sizeMb = String.format("%.2f MB", result.apkFile.length() / (1024.0 * 1024.0))
                if (result.installDispatched) {
                    tvStatusBar.text = "已生成「${result.displayName}」（$sizeMb），请完成系统安装器确认"
                } else {
                    tvStatusBar.text = "请先授予「安装未知应用」权限后再次点击创建分身"
                    Toast.makeText(
                        this@MainActivity,
                        "请先允许 InfiniteCloner 安装未知应用，授权后返回再试",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }.onFailure { err ->
                val msg = when (err) {
                    is IncompatibleSourceAppException -> err.message ?: "该源应用架构不兼容"
                    else -> "创建分身失败：${err.message ?: err.javaClass.simpleName}"
                }
                tvStatusBar.text = msg
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
            }
        }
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
            holder.tvPackageInfo.text = "${item.packageName} · v${item.versionName}"

            val icon = runCatching { packageManager.getApplicationIcon(item.packageName) }.getOrNull()
            holder.ivAppIcon.setImageDrawable(icon)

            if (item.canCreateClone) {
                holder.tvWarning.visibility = View.GONE
                val isBusy = busyPackage == item.packageName
                holder.btnCreate.isEnabled = busyPackage == null
                holder.btnCreate.text = if (isBusy) "构建中…" else "创建分身 #1"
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
            val tvWarning: TextView = view.findViewById(R.id.tvCompatibilityWarning)
            val btnCreate: Button = view.findViewById(R.id.btnCreateClone)
        }
    }
}
