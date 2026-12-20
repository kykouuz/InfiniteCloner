package com.infinitecloner.manager

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.infinitecloner.core.clone.BatchCloneProgress
import com.infinitecloner.core.clone.BatchCloneRequest
import com.infinitecloner.core.clone.BatchCloneStage
import com.infinitecloner.core.clone.BatchLifecycleOperation
import com.infinitecloner.core.clone.BatchLifecycleProgress
import com.infinitecloner.core.clone.BatchLifecycleStage
import com.infinitecloner.core.clone.CloneOrchestrator
import com.infinitecloner.core.clone.DataClearMode
import com.infinitecloner.core.clone.IncompatibleSourceAppException
import com.infinitecloner.core.clone.InstallMode
import com.infinitecloner.core.clone.InstalledCloneGroup
import com.infinitecloner.core.clone.InstalledCloneInfo
import com.infinitecloner.core.clone.ManagerWorkspaceSnapshot
import com.infinitecloner.core.clone.ShizukuStatus
import com.infinitecloner.core.clone.SourceAppCatalogItem
import com.infinitecloner.core.clone.WorkspaceSyncOutcomeKind
import com.infinitecloner.core.clone.WorkspaceSyncResult
import com.infinitecloner.manager.shizuku.ShizukuApkInstaller
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity(), CloneGroupActions {

    private enum class HomeTab {
        INSTALLED_CLONES,
        CREATE_CLONES,
    }

    private lateinit var shizukuInstaller: ShizukuApkInstaller
    private lateinit var orchestrator: CloneOrchestrator
    private lateinit var workspaceCoordinator: WorkspaceSessionCoordinator
    private lateinit var iconLoader: AndroidAppIconLoader

    private lateinit var viewShizukuDot: View
    private lateinit var tvShizukuStatus: TextView
    private lateinit var btnAuthorizeShizuku: TextView
    private lateinit var btnOriginOsPower: TextView
    private lateinit var btnTabClones: LinearLayout
    private lateinit var ivTabClonesIcon: ImageView
    private lateinit var tvTabClonesLabel: TextView
    private lateinit var btnTabSources: LinearLayout
    private lateinit var ivTabSourcesIcon: ImageView
    private lateinit var tvTabSourcesLabel: TextView
    private lateinit var layoutBatchProgress: LinearLayout
    private lateinit var tvBatchProgressTitle: TextView
    private lateinit var pbBatchProgress: ProgressBar
    private lateinit var tvBatchProgressDetail: TextView
    private lateinit var tvStatusBar: TextView
    private lateinit var etSearch: EditText
    private lateinit var btnClearSearch: ImageView
    private lateinit var swipeRefreshClones: SwipeRefreshLayout
    private lateinit var swipeRefreshSources: SwipeRefreshLayout
    private lateinit var layoutEmptyClones: LinearLayout
    private lateinit var layoutEmptySearch: LinearLayout
    private lateinit var layoutEmptySourcesSearch: LinearLayout
    private lateinit var rvCloneGroups: RecyclerView
    private lateinit var rvSourceApps: RecyclerView

    private lateinit var sourceAdapter: SourceAppAdapter
    private lateinit var cloneGroupAdapter: InstalledCloneGroupAdapter

    private var activeTab: HomeTab = HomeTab.INSTALLED_CLONES
    private var allSourceApps: List<SourceAppCatalogItem> = emptyList()
    private var allCloneGroups: List<InstalledCloneGroup> = emptyList()
    private var defaultSourceStatusSummary: String = ""
    private var defaultClonesStatusSummary: String = ""
    private var recentOperationBanner: String? = null
    private var busyOperationLabel: String? = null
    private var busySourcePackageName: String? = null
    private var isOpeningDialog: Boolean = false
    private var isManualRefreshing: Boolean = false
    private var isActivityResumed: Boolean = false
    private var hasCompletedInitialLoad: Boolean = false
    private var hasPausedAfterInitialLoad: Boolean = false
    private var loadStateJob: Job? = null
    private var foregroundBroadcastSyncJob: Job? = null

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread { if (!isDestroyed) updateShizukuStatusUi() }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread { if (!isDestroyed) updateShizukuStatusUi() }
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    updateShizukuStatusUi()
                    val msg = if (grantResult == PackageManager.PERMISSION_GRANTED) {
                        "Shizuku 授权成功，批量安装、覆写升级、换机重置与卸载将自动静默完成"
                    } else {
                        "未授予 Shizuku 权限，将自动平滑回退系统标准安装/卸载确认"
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        shizukuInstaller = ShizukuApkInstaller(this)
        orchestrator = ManagerOrchestratorFactory.create(
            context = this,
            privilegedInstaller = shizukuInstaller,
        )
        workspaceCoordinator = WorkspaceSessionCoordinator.forOrchestrator(orchestrator)
        iconLoader = AndroidAppIconLoader(this)
        iconLoader.observePackageChanges { action, packageName ->
            onDevicePackageBroadcast(action, packageName)
        }

        viewShizukuDot = findViewById(R.id.viewShizukuDot)
        tvShizukuStatus = findViewById(R.id.tvShizukuStatus)
        btnAuthorizeShizuku = findViewById(R.id.btnAuthorizeShizuku)
        btnOriginOsPower = findViewById(R.id.btnOriginOsPower)
        btnTabClones = findViewById(R.id.btnTabClones)
        ivTabClonesIcon = findViewById(R.id.ivTabClonesIcon)
        tvTabClonesLabel = findViewById(R.id.tvTabClonesLabel)
        btnTabSources = findViewById(R.id.btnTabSources)
        ivTabSourcesIcon = findViewById(R.id.ivTabSourcesIcon)
        tvTabSourcesLabel = findViewById(R.id.tvTabSourcesLabel)
        layoutBatchProgress = findViewById(R.id.layoutBatchProgress)
        tvBatchProgressTitle = findViewById(R.id.tvBatchProgressTitle)
        pbBatchProgress = findViewById(R.id.pbBatchProgress)
        tvBatchProgressDetail = findViewById(R.id.tvBatchProgressDetail)
        tvStatusBar = findViewById(R.id.tvStatusBar)
        etSearch = findViewById(R.id.etSearch)
        btnClearSearch = findViewById(R.id.btnClearSearch)
        swipeRefreshClones = findViewById(R.id.swipeRefreshClones)
        swipeRefreshSources = findViewById(R.id.swipeRefreshSources)
        layoutEmptyClones = findViewById(R.id.layoutEmptyClones)
        layoutEmptySearch = findViewById(R.id.layoutEmptySearch)
        layoutEmptySourcesSearch = findViewById(R.id.layoutEmptySourcesSearch)
        rvCloneGroups = findViewById(R.id.rvCloneGroups)
        rvSourceApps = findViewById(R.id.rvSourceApps)

        SystemBarInsetsHelper.applyLightEdgeToEdge(
            activity = this,
            topInsetTarget = findViewById(R.id.layoutTopHeader),
            bottomInsetTargets = listOf<View>(
                findViewById<View>(R.id.layoutFloatingNavContainer),
                rvCloneGroups,
                rvSourceApps,
            ),
        )

        configureSwipeRefreshLayouts()

        btnAuthorizeShizuku.setOnClickListener {
            shizukuInstaller.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
        }
        findViewById<ImageButton>(R.id.btnOpenHelp).setOnClickListener {
            showUsageGuideDialog()
        }
        findViewById<ImageButton>(R.id.btnOpenDiagnostics).setOnClickListener {
            startActivity(Intent(this, DiagnosticsActivity::class.java))
        }
        findViewById<ImageButton>(R.id.btnOpenSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        btnClearSearch.setOnClickListener {
            etSearch.text?.clear()
        }
        findViewById<TextView>(R.id.btnEmptyClearSearch).setOnClickListener {
            etSearch.text?.clear()
        }
        findViewById<TextView>(R.id.btnEmptySourcesClearSearch).setOnClickListener {
            etSearch.text?.clear()
        }
        if (OriginOsSettingsNavigator.isVivoOriginOsDevice()) {
            btnOriginOsPower.visibility = View.VISIBLE
            btnOriginOsPower.setOnClickListener {
                val opened = OriginOsSettingsNavigator.openOriginOsPowerSettings(this)
                if (!opened) {
                    Toast.makeText(
                        this,
                        "请点击具体分身实例的「保活/权限」进入耗电与自启动设置",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
        btnTabClones.setOnClickListener { switchTab(HomeTab.INSTALLED_CLONES) }
        btnTabSources.setOnClickListener { switchTab(HomeTab.CREATE_CLONES) }
        findViewById<TextView>(R.id.btnGoCreateFirstClone).setOnClickListener {
            switchTab(HomeTab.CREATE_CLONES)
        }

        cloneGroupAdapter = InstalledCloneGroupAdapter(
            iconLoader = iconLoader,
            actions = this,
        )
        rvCloneGroups.layoutManager = LinearLayoutManager(this)
        rvCloneGroups.adapter = cloneGroupAdapter

        sourceAdapter = SourceAppAdapter(
            iconLoader = iconLoader,
            onCreateClick = ::openBatchCreateDialog,
        )
        rvSourceApps.layoutManager = LinearLayoutManager(this)
        rvSourceApps.adapter = sourceAdapter

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                btnClearSearch.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                recentOperationBanner = null
                applyCurrentTabFilter()
            }
        })

        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        }

        updateShizukuStatusUi()
        renderTabChrome()
        loadInitialWorkspaceState()
    }

    override fun onStart() {
        super.onStart()
        // Keep foreground activity registered across translucent system install/uninstall confirmation
        // dialogs (which only trigger onPause) so item #2+ in non-Shizuku batches avoid Android 14/15 BAL blocks.
        SystemInstallResultReceiver.setForegroundActivity(this)
        AppForegroundTracker.onActivityStarted(this)
    }

    override fun onResume() {
        super.onResume()
        isActivityResumed = true
        SystemInstallResultReceiver.setForegroundActivity(this)
        AppForegroundTracker.onActivityResumed(this)
        SystemInstallResultReceiver.dispatchDeferredConfirmIfAny(this)
        updateShizukuStatusUi()
        if (hasCompletedInitialLoad && hasPausedAfterInitialLoad && busyOperationLabel == null && !isManualRefreshing) {
            hasPausedAfterInitialLoad = false
            if (workspaceCoordinator.shouldSyncOnForegroundReturn()) {
                if (loadStateJob?.isActive != true || workspaceCoordinator.hasPendingPackageChanges()) {
                    syncWorkspaceIncrementallyOnBackground("Foreground return")
                }
            } else {
                Log.i(
                    TAG,
                    "Foreground return skipped sync: within ${WorkspaceSessionCoordinator.DEFAULT_FOREGROUND_THROTTLE_MS}ms throttle and no package change broadcast",
                )
            }
        }
    }

    override fun onPause() {
        isActivityResumed = false
        foregroundBroadcastSyncJob?.cancel()
        if (busyOperationLabel == null) {
            hasPausedAfterInitialLoad = true
        }
        AppForegroundTracker.onActivityPaused(this)
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        AppForegroundTracker.onActivityWindowFocusChanged(this, hasFocus)
    }

    override fun onDestroy() {
        foregroundBroadcastSyncJob?.cancel()
        loadStateJob?.cancel()
        iconLoader.shutdown()
        AppForegroundTracker.onActivityDestroyed(this)
        SystemInstallResultReceiver.clearForegroundActivity(this)
        runCatching {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        }
        shizukuInstaller.release()
        super.onDestroy()
    }

    private fun switchTab(target: HomeTab) {
        if (activeTab == target) return
        activeTab = target
        recentOperationBanner = null
        renderTabChrome()
        applyCurrentTabFilter()
    }

    private fun renderTabChrome() {
        val totalClones = allCloneGroups.sumOf { it.clones.size }
        tvTabClonesLabel.text = if (totalClones > 0) "已装分身 ($totalClones)" else getString(R.string.tab_installed_clones)
        tvTabSourcesLabel.text = getString(R.string.tab_create_clones)

        if (activeTab == HomeTab.INSTALLED_CLONES) {
            btnTabClones.setBackgroundResource(R.drawable.bg_floating_tab_selected)
            tvTabClonesLabel.setTextColor(0xFF1D4ED8.toInt())
            tvTabClonesLabel.setTypeface(null, Typeface.BOLD)
            ivTabClonesIcon.setColorFilter(0xFF1D4ED8.toInt())

            btnTabSources.background = null
            tvTabSourcesLabel.setTextColor(0xFF475569.toInt())
            tvTabSourcesLabel.setTypeface(null, Typeface.NORMAL)
            ivTabSourcesIcon.setColorFilter(0xFF475569.toInt())

            etSearch.setHint(R.string.search_clones_hint)
        } else {
            btnTabSources.setBackgroundResource(R.drawable.bg_floating_tab_selected)
            tvTabSourcesLabel.setTextColor(0xFF1D4ED8.toInt())
            tvTabSourcesLabel.setTypeface(null, Typeface.BOLD)
            ivTabSourcesIcon.setColorFilter(0xFF1D4ED8.toInt())

            btnTabClones.background = null
            tvTabClonesLabel.setTextColor(0xFF475569.toInt())
            tvTabClonesLabel.setTypeface(null, Typeface.NORMAL)
            ivTabClonesIcon.setColorFilter(0xFF475569.toInt())

            etSearch.setHint(R.string.search_hint)
        }
    }

    private fun updateShizukuStatusUi() {
        val dotColor: Int
        when (orchestrator.currentShizukuStatus()) {
            ShizukuStatus.READY -> {
                dotColor = 0xFF10B981.toInt()
                tvShizukuStatus.text = "Shizuku 已就绪"
                tvShizukuStatus.setTextColor(0xFF065F46.toInt())
                btnAuthorizeShizuku.visibility = View.GONE
            }

            ShizukuStatus.PERMISSION_REQUIRED -> {
                dotColor = 0xFFF59E0B.toInt()
                tvShizukuStatus.text = "Shizuku 待授权"
                tvShizukuStatus.setTextColor(0xFF92400E.toInt())
                btnAuthorizeShizuku.visibility = View.VISIBLE
            }

            ShizukuStatus.NOT_RUNNING -> {
                dotColor = 0xFF94A3B8.toInt()
                tvShizukuStatus.text = "Shizuku 未启动 · 系统确认"
                tvShizukuStatus.setTextColor(0xFF475569.toInt())
                btnAuthorizeShizuku.visibility = View.GONE
            }

            ShizukuStatus.NOT_INSTALLED -> {
                dotColor = 0xFF94A3B8.toInt()
                tvShizukuStatus.text = "未安装 Shizuku · 系统确认"
                tvShizukuStatus.setTextColor(0xFF475569.toInt())
                btnAuthorizeShizuku.visibility = View.GONE
            }
        }
        (viewShizukuDot.background?.mutate() as? GradientDrawable)?.setColor(dotColor)
    }

    private fun showUsageGuideDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.usage_guide_title)
            .setMessage(R.string.usage_guide_body)
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun updateStatusBar(message: String?) {
        val trimmed = message?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            tvStatusBar.text = ""
            tvStatusBar.visibility = View.GONE
        } else {
            tvStatusBar.text = trimmed
            tvStatusBar.visibility = View.VISIBLE
        }
    }

    private fun configureSwipeRefreshLayouts() {
        swipeRefreshClones.setColorSchemeColors(0xFF1D4ED8.toInt())
        swipeRefreshSources.setColorSchemeColors(0xFF1D4ED8.toInt())
        swipeRefreshClones.setOnChildScrollUpCallback { _, _ ->
            rvCloneGroups.visibility == View.VISIBLE && rvCloneGroups.canScrollVertically(-1)
        }
        swipeRefreshClones.setOnRefreshListener { startManualFullRefresh() }
        swipeRefreshSources.setOnRefreshListener { startManualFullRefresh() }
        updateSwipeRefreshState()
    }

    private fun updateSwipeRefreshState() {
        val enabled = busyOperationLabel == null
        swipeRefreshClones.isEnabled = enabled
        swipeRefreshSources.isEnabled = enabled
        if (!enabled) {
            swipeRefreshClones.isRefreshing = false
            swipeRefreshSources.isRefreshing = false
        } else {
            swipeRefreshClones.isRefreshing = isManualRefreshing && activeTab == HomeTab.INSTALLED_CLONES
            swipeRefreshSources.isRefreshing = isManualRefreshing && activeTab == HomeTab.CREATE_CLONES
        }
    }

    private fun onDevicePackageBroadcast(action: String?, packageName: String?) {
        val markedDirty = workspaceCoordinator.onPackageChangedBroadcast(action, packageName)
        if (isFinishing || isDestroyed || !hasCompletedInitialLoad) return
        applyCurrentTabFilter()
        if (markedDirty &&
            isActivityResumed &&
            busyOperationLabel == null &&
            !isManualRefreshing &&
            !isOpeningDialog
        ) {
            scheduleForegroundBroadcastSync()
        }
    }

    private fun scheduleForegroundBroadcastSync() {
        foregroundBroadcastSyncJob?.cancel()
        foregroundBroadcastSyncJob = lifecycleScope.launch {
            delay(FOREGROUND_BROADCAST_DEBOUNCE_MS)
            if (isFinishing || isDestroyed || !isActivityResumed || busyOperationLabel != null || isManualRefreshing) {
                return@launch
            }
            syncWorkspaceIncrementallyOnBackground("Foreground package broadcast")
        }
    }

    private fun loadInitialWorkspaceState() {
        loadStateJob?.cancel()
        loadStateJob = lifecycleScope.launch {
            val startMs = SystemClock.elapsedRealtime()
            val result = withContext(Dispatchers.IO) {
                workspaceCoordinator.loadInitial {
                    Log.i(TAG, "SQLite workspace cache miss/empty; running full package scan")
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && busyOperationLabel == null) {
                            updateStatusBar("正在扫描已装分身实例与第三方源应用…")
                        }
                    }
                }
            }
            if (isFinishing || isDestroyed) return@launch
            val elapsedMs = SystemClock.elapsedRealtime() - startMs
            val sourceDesc = if (result.fromCache) {
                "Cold start rendered from SQLite workspace cache"
            } else {
                "Full workspace scan completed and cached to SQLite"
            }
            Log.i(
                TAG,
                "$sourceDesc in ${elapsedMs}ms " +
                    "(${result.snapshot.cloneGroups.size} clone groups, ${result.snapshot.sourceApps.size} source apps)",
            )
            applyLoadedSnapshot(result.snapshot)

            if (result.fromCache) {
                runIncrementalSyncStep("Cold-start background")
            }
        }
    }

    private fun syncWorkspaceIncrementallyOnBackground(trigger: String) {
        foregroundBroadcastSyncJob?.cancel()
        loadStateJob?.cancel()
        loadStateJob = lifecycleScope.launch {
            runIncrementalSyncStep(trigger)
        }
    }

    private suspend fun runIncrementalSyncStep(trigger: String) {
        val startMs = SystemClock.elapsedRealtime()
        val syncResult = try {
            withContext(Dispatchers.IO) {
                workspaceCoordinator.syncAfterColdStartOrForeground()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            Log.w(TAG, "$trigger incremental sync failed", err)
            return
        }
        if (isFinishing || isDestroyed) return
        applyIncrementalSyncResult(
            trigger = trigger,
            syncResult = syncResult,
            elapsedMs = SystemClock.elapsedRealtime() - startMs,
        )
    }

    private fun applyIncrementalSyncResult(
        trigger: String,
        syncResult: WorkspaceSyncResult,
        elapsedMs: Long,
    ) {
        when (syncResult.outcome) {
            WorkspaceSyncOutcomeKind.UNCHANGED -> {
                Log.i(
                    TAG,
                    "$trigger fingerprint diff completed in ${elapsedMs}ms: no changes (skipped APK unpack & SQLite write)",
                )
            }
            WorkspaceSyncOutcomeKind.INCREMENTAL_UPDATED -> {
                Log.i(
                    TAG,
                    "$trigger incremental sync applied ${syncResult.changedPackageCount} changed / " +
                        "${syncResult.removedPackageCount} removed packages in ${elapsedMs}ms",
                )
                recentOperationBanner = null
                applyLoadedSnapshot(syncResult.snapshot)
            }
            WorkspaceSyncOutcomeKind.FULL_REBUILT -> {
                Log.i(
                    TAG,
                    "$trigger rebuilt SQLite workspace cache in ${elapsedMs}ms " +
                        "(${syncResult.snapshot.cloneGroups.size} clone groups, ${syncResult.snapshot.sourceApps.size} source apps)",
                )
                recentOperationBanner = null
                applyLoadedSnapshot(syncResult.snapshot)
            }
        }
    }

    private fun startManualFullRefresh() {
        if (busyOperationLabel != null || isOpeningDialog || isManualRefreshing) {
            updateSwipeRefreshState()
            return
        }
        isManualRefreshing = true
        updateSwipeRefreshState()
        foregroundBroadcastSyncJob?.cancel()
        loadStateJob?.cancel()
        if (busyOperationLabel == null) {
            updateStatusBar("正在执行全量实机校对并重建本地缓存…")
        }
        loadStateJob = lifecycleScope.launch {
            val startMs = SystemClock.elapsedRealtime()
            try {
                val snapshot = withContext(Dispatchers.IO) {
                    workspaceCoordinator.forceFullRefresh()
                }
                if (isFinishing || isDestroyed) return@launch
                val elapsedMs = SystemClock.elapsedRealtime() - startMs
                val totalClones = snapshot.cloneGroups.sumOf { it.clones.size }
                val summary = "已刷新：${snapshot.cloneGroups.size} 组分身（共 $totalClones 个）、${snapshot.sourceApps.size} 个源应用"
                Log.i(
                    TAG,
                    "Manual pull-to-refresh rebuilt SQLite workspace cache in ${elapsedMs}ms " +
                        "(${snapshot.cloneGroups.size} clone groups, ${snapshot.sourceApps.size} source apps)",
                )
                isManualRefreshing = false
                updateSwipeRefreshState()
                recentOperationBanner = null
                applyLoadedSnapshot(snapshot)
                Toast.makeText(this@MainActivity, summary, Toast.LENGTH_SHORT).show()
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                if (isFinishing || isDestroyed) return@launch
                val message = "全量刷新失败：${err.message ?: err.javaClass.simpleName}"
                Log.w(TAG, "Manual pull-to-refresh failed", err)
                updateStatusBar(message)
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
            } finally {
                if (!isFinishing && !isDestroyed) {
                    isManualRefreshing = false
                    updateSwipeRefreshState()
                }
            }
        }
    }

    private fun reloadLiveWorkspaceSnapshot(statusBannerOverride: String) {
        recentOperationBanner = statusBannerOverride
        foregroundBroadcastSyncJob?.cancel()
        loadStateJob?.cancel()
        loadStateJob = lifecycleScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                workspaceCoordinator.forceFullRefresh()
            }
            if (isFinishing || isDestroyed) return@launch
            applyLoadedSnapshot(snapshot, statusBannerOverride = statusBannerOverride)
        }
    }

    private fun applyLoadedSnapshot(
        snapshot: ManagerWorkspaceSnapshot,
        statusBannerOverride: String? = null,
    ) {
        if (statusBannerOverride != null) {
            recentOperationBanner = statusBannerOverride
        }
        hasCompletedInitialLoad = true
        iconLoader.invalidateChangedPackages(snapshot)
        allCloneGroups = snapshot.cloneGroups
        allSourceApps = snapshot.sourceApps

        val pendingUpgradeGroups = snapshot.cloneGroups.count { it.needsOverlayUpgrade }

        defaultClonesStatusSummary = if (pendingUpgradeGroups > 0) {
            "有 $pendingUpgradeGroups 组源应用大版本已更新，建议点击卡片内「一键无损覆盖升级」"
        } else {
            ""
        }
        defaultSourceStatusSummary = ""

        renderTabChrome()
        applyCurrentTabFilter()
    }

    private fun applyCurrentTabFilter() {
        val rawQuery = etSearch.text?.toString().orEmpty()
        val trimmed = rawQuery.trim().lowercase()
        val isBusy = busyOperationLabel != null

        if (activeTab == HomeTab.INSTALLED_CLONES) {
            swipeRefreshSources.visibility = View.GONE
            swipeRefreshClones.visibility = View.VISIBLE
            val filteredGroups = if (trimmed.isEmpty()) {
                allCloneGroups
            } else {
                allCloneGroups.filter { group ->
                    group.sourceDisplayName.lowercase().contains(trimmed) ||
                        group.sourcePackageName.lowercase().contains(trimmed) ||
                        group.clones.any { clone ->
                            clone.displayName.lowercase().contains(trimmed) ||
                                (clone.remark?.lowercase()?.contains(trimmed) == true) ||
                                clone.clonePackageName.lowercase().contains(trimmed)
                        }
                }
            }
            cloneGroupAdapter.submit(filteredGroups, isBusy = isBusy, iconRevision = iconLoader.revision())

            if (allCloneGroups.isEmpty() && trimmed.isEmpty()) {
                layoutEmptyClones.visibility = View.VISIBLE
                layoutEmptySearch.visibility = View.GONE
                rvCloneGroups.visibility = View.GONE
            } else if (trimmed.isNotEmpty() && filteredGroups.isEmpty()) {
                layoutEmptyClones.visibility = View.GONE
                layoutEmptySearch.visibility = View.VISIBLE
                rvCloneGroups.visibility = View.GONE
            } else {
                layoutEmptyClones.visibility = View.GONE
                layoutEmptySearch.visibility = View.GONE
                rvCloneGroups.visibility = View.VISIBLE
            }

            if (!isBusy) {
                updateStatusBar(
                    when {
                        trimmed.isNotEmpty() && filteredGroups.isEmpty() -> ""
                        trimmed.isNotEmpty() ->
                            "共筛选出 ${filteredGroups.size} 组（${filteredGroups.sumOf { it.clones.size }} 个分身）"
                        else -> recentOperationBanner ?: defaultClonesStatusSummary
                    },
                )
            }
        } else {
            swipeRefreshClones.visibility = View.GONE
            swipeRefreshSources.visibility = View.VISIBLE
            layoutEmptyClones.visibility = View.GONE
            layoutEmptySearch.visibility = View.GONE
            rvCloneGroups.visibility = View.GONE

            val filteredSources = if (trimmed.isEmpty()) {
                allSourceApps
            } else {
                allSourceApps.filter {
                    it.displayName.lowercase().contains(trimmed) ||
                        it.packageName.lowercase().contains(trimmed)
                }
            }
            sourceAdapter.submit(
                newItems = filteredSources,
                busyPackageName = busySourcePackageName,
                globalBusy = isBusy,
                iconRevision = iconLoader.revision(),
            )

            if (trimmed.isNotEmpty() && filteredSources.isEmpty()) {
                layoutEmptySourcesSearch.visibility = View.VISIBLE
                rvSourceApps.visibility = View.GONE
            } else {
                layoutEmptySourcesSearch.visibility = View.GONE
                rvSourceApps.visibility = View.VISIBLE
            }

            if (!isBusy) {
                updateStatusBar(
                    when {
                        trimmed.isNotEmpty() && filteredSources.isEmpty() -> ""
                        trimmed.isNotEmpty() ->
                            "共筛选出 ${filteredSources.size} 个匹配「${rawQuery.trim()}」的源应用"
                        else -> recentOperationBanner ?: defaultSourceStatusSummary
                    },
                )
            }
        }
        updateSwipeRefreshState()
    }

    override fun onAddClone(group: InstalledCloneGroup) {
        openBatchCreateForSource(
            source = RequiredPackage(group.sourcePackageName, group.sourceDisplayName),
            cachedCatalogItem = allSourceApps.firstOrNull { it.packageName == group.sourcePackageName },
        )
    }

    override fun onLaunchClone(clone: InstalledCloneInfo) {
        guardAndPrepareOnIo(
            requirement = cloneOnlyRequirement(clone),
            prepareOnIo = { Unit },
            onReady = {
                val launched = runCatching { orchestrator.launchClone(clone.clonePackageName) }.getOrDefault(false)
                if (!launched) {
                    Toast.makeText(this, "无法启动「${clone.displayName}」，请确认该分身已正确安装", Toast.LENGTH_SHORT).show()
                }
            },
        )
    }

    override fun onOpenKeepAlive(clone: InstalledCloneInfo) {
        guardAndPrepareOnIo(
            requirement = cloneOnlyRequirement(clone),
            prepareOnIo = { Unit },
            onReady = {
                val opened = runCatching { orchestrator.openCloneKeepAliveSettings(clone.clonePackageName) }.getOrDefault(false)
                if (opened) {
                    val tip = if (OriginOsSettingsNavigator.isVivoOriginOsDevice()) {
                        "已打开「${clone.displayName}」设置：请在「耗电」开启「允许后台高耗电」，在「权限」按需开启自启动"
                    } else {
                        "已打开「${clone.displayName}」系统应用详情与电池/权限设置"
                    }
                    Toast.makeText(this, tip, Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, "未能拉起系统设置，请手动在系统设置中查找「${clone.displayName}」", Toast.LENGTH_SHORT).show()
                }
            },
        )
    }

    override fun onEditRemark(clone: InstalledCloneInfo) {
        guardAndPrepareOnIo(
            requirement = cloneWithSourceRequirement(clone),
            prepareOnIo = { Unit },
            onReady = {
                CloneLifecycleDialogHelper.showEditRemarkDialog(
                    activity = this,
                    clone = clone,
                    installMode = orchestrator.currentInstallMode(),
                    onConfirm = { newRemark -> startUpdateRemark(clone, newRemark) },
                )
            },
        )
    }

    override fun onResetDevice(clone: InstalledCloneInfo) {
        guardAndPrepareOnIo(
            requirement = cloneWithSourceRequirement(clone),
            prepareOnIo = { Unit },
            onReady = {
                CloneLifecycleDialogHelper.showResetDeviceConfirmDialog(
                    activity = this,
                    clone = clone,
                    installMode = orchestrator.currentInstallMode(),
                    onConfirm = { startDeviceReset(clone) },
                )
            },
        )
    }

    override fun onUpgradeGroup(group: InstalledCloneGroup) {
        guardAndPrepareOnIo(
            requirement = PackagePresenceRequirement.GroupAction(
                source = RequiredPackage(group.sourcePackageName, group.sourceDisplayName),
                requireSourceInstalled = true,
                clonePackageNames = group.clones.map { it.clonePackageName },
            ),
            prepareOnIo = { Unit },
            onReady = {
                CloneLifecycleDialogHelper.showOverlayUpgradeConfirmDialog(
                    activity = this,
                    group = group,
                    installMode = orchestrator.currentInstallMode(),
                    onConfirm = { startGroupOverlayUpgrade(group) },
                )
            },
        )
    }

    override fun onUninstallClone(clone: InstalledCloneInfo) {
        guardAndPrepareOnIo(
            requirement = cloneOnlyRequirement(clone),
            prepareOnIo = { Unit },
            onReady = {
                CloneLifecycleDialogHelper.showUninstallSingleConfirmDialog(
                    activity = this,
                    clone = clone,
                    installMode = orchestrator.currentInstallMode(),
                    onConfirm = { startSingleUninstall(clone) },
                )
            },
        )
    }

    override fun onUninstallGroup(group: InstalledCloneGroup) {
        guardAndPrepareOnIo(
            requirement = PackagePresenceRequirement.GroupAction(
                source = RequiredPackage(group.sourcePackageName, group.sourceDisplayName),
                requireSourceInstalled = false,
                clonePackageNames = group.clones.map { it.clonePackageName },
            ),
            prepareOnIo = { Unit },
            onReady = {
                CloneLifecycleDialogHelper.showUninstallGroupConfirmDialog(
                    activity = this,
                    group = group,
                    installMode = orchestrator.currentInstallMode(),
                    onConfirm = { startGroupUninstall(group) },
                )
            },
        )
    }

    private fun cloneOnlyRequirement(clone: InstalledCloneInfo): PackagePresenceRequirement =
        PackagePresenceRequirement.AllRequired(
            listOf(RequiredPackage(clone.clonePackageName, clone.displayName)),
        )

    private fun cloneWithSourceRequirement(clone: InstalledCloneInfo): PackagePresenceRequirement =
        PackagePresenceRequirement.AllRequired(
            listOf(
                RequiredPackage(clone.clonePackageName, clone.displayName),
                RequiredPackage(clone.sourcePackageName, clone.sourceDisplayName),
            ),
        )

    private fun <T> guardAndPrepareOnIo(
        requirement: PackagePresenceRequirement,
        prepareOnIo: () -> T,
        onReady: (T) -> Unit,
    ) {
        if (busyOperationLabel != null || isOpeningDialog || isManualRefreshing) return
        isOpeningDialog = true
        lifecycleScope.launch {
            try {
                val outcome = withContext(Dispatchers.IO) {
                    val check = workspaceCoordinator.verifyPackagePresenceOrRefresh(requirement)
                    if (check is PackagePresenceResult.MissingAndRefreshed) {
                        check to null
                    } else {
                        check to prepareOnIo()
                    }
                }
                if (isFinishing || isDestroyed) return@launch
                when (val check = outcome.first) {
                    PackagePresenceResult.Present -> {
                        @Suppress("UNCHECKED_CAST")
                        onReady(outcome.second as T)
                    }

                    is PackagePresenceResult.MissingAndRefreshed -> {
                        loadStateJob?.cancel()
                        val message = "「${check.missingDisplayName}」当前未安装，已刷新列表"
                        Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
                        applyLoadedSnapshot(
                            snapshot = check.refreshedSnapshot,
                            statusBannerOverride = message,
                        )
                    }
                }
            } finally {
                isOpeningDialog = false
            }
        }
    }

    private fun startUpdateRemark(clone: InstalledCloneInfo, newRemark: String?) {
        runLifecycleTask(
            label = "修改备注",
            title = "正在无损覆盖修改「${clone.displayName}」备注…",
            detail = "保留全部本地登录数据与虚拟设备档案，重新打包签名并覆盖安装…",
            indeterminate = true,
            errorPrefix = "修改备注失败",
            block = { orchestrator.updateCloneRemark(clone.clonePackageName, newRemark) },
            onBeforeReload = { iconLoader.invalidatePackage(clone.clonePackageName) },
            formatSuccess = { res ->
                when {
                    res.succeeded ->
                        "已无损更新备注为「${res.displayName}」（本地数据与虚拟设备档案保持不变）"
                    res.cancelled ->
                        "已取消修改「${clone.displayName}」备注（本地数据与虚拟设备档案保持不变）"
                    else ->
                        "备注覆盖未完成：${res.errorMessage ?: "请检查安装权限"}"
                }
            },
        )
    }

    private fun startDeviceReset(clone: InstalledCloneInfo) {
        runLifecycleTask(
            label = "换机重置",
            title = "正在对「${clone.displayName}」执行一键换机重置…",
            detail = "正在轮换全新 ANDROID_ID / OAID 虚拟设备档案并清空本地登录数据…",
            indeterminate = true,
            errorPrefix = "换机重置失败",
            block = { orchestrator.resetCloneDevice(clone.clonePackageName) },
            onBeforeReload = { iconLoader.invalidatePackage(clone.clonePackageName) },
            formatSuccess = { res ->
                when {
                    res.succeeded -> {
                        val digest = CloneOrchestrator.formatVirtualDeviceProfileDigest(res.virtualDeviceProfile)
                        val clearText = when (res.dataClearMode) {
                            DataClearMode.SHIZUKU_PM_CLEAR -> "已通过 Shizuku 立即清空本地数据"
                            DataClearMode.DEFERRED_SELF_WIPE -> "下次启动首帧将自动自清空旧数据"
                            DataClearMode.NONE -> ""
                        }
                        "「${res.displayName}」换机重置完成（$clearText · 新档案 $digest）"
                    }
                    res.cancelled ->
                        "已取消对「${clone.displayName}」的换机重置（本地数据与虚拟设备档案保持不变）"
                    else ->
                        "换机重置未完成：${res.errorMessage ?: "请检查安装权限"}"
                }
            },
        )
    }

    private fun startGroupOverlayUpgrade(group: InstalledCloneGroup) {
        runLifecycleTask(
            label = "无损覆盖升级",
            title = "正在为「${group.sourceDisplayName}」无损覆盖升级 ${group.clones.size} 个分身…",
            detail = "正在准备同步新版权限与核心声明（完整保留登录态与虚拟设备档案）…",
            indeterminate = false,
            maxProgress = group.clones.size * 100,
            errorPrefix = "无损覆盖升级失败",
            onBeforeReload = { batch ->
                batch.items.forEach { iconLoader.invalidatePackage(it.clonePackageName) }
            },
            block = {
                orchestrator.upgradeClonesForSource(
                    sourcePackageName = group.sourcePackageName,
                    onProgress = { progress ->
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                renderLifecycleProgress(group.sourceDisplayName, progress)
                            }
                        }
                    },
                )
            },
            formatSuccess = { batch ->
                val modeDesc = formatBatchMode(batch.installModeUsed, batch.fellBackToSystemInstaller)
                when {
                    batch.uncompletedCount == 0 ->
                        "已完成「${group.sourceDisplayName}」全部 ${batch.succeededCount} 个分身无损覆盖升级（$modeDesc，登录态与虚拟设备档案完好保留）"
                    batch.cancelled ->
                        "已取消「${group.sourceDisplayName}」无损覆盖升级：成功 ${batch.succeededCount} 个，未完成 ${batch.uncompletedCount} 个（$modeDesc）"
                    else -> {
                        val firstError = batch.items.firstOrNull { !it.succeeded }?.errorMessage.orEmpty()
                        val detail = if (firstError.isNotBlank()) "：$firstError" else ""
                        "「${group.sourceDisplayName}」覆盖升级完成：成功 ${batch.succeededCount} 个，未完成 ${batch.uncompletedCount} 个（$modeDesc）$detail"
                    }
                }
            },
        )
    }

    private fun startSingleUninstall(clone: InstalledCloneInfo) {
        runLifecycleTask(
            label = "卸载分身",
            title = "正在卸载「${clone.displayName}」（槽位 #${clone.slotNumber}）…",
            detail = if (orchestrator.currentInstallMode() == InstallMode.SHIZUKU_SILENT) {
                "正在通过 Shizuku 静默卸载…"
            } else {
                "请在弹出的系统窗口中确认卸载…"
            },
            indeterminate = true,
            errorPrefix = "卸载分身失败",
            block = { orchestrator.uninstallClone(clone.clonePackageName) },
            onBeforeReload = { iconLoader.invalidatePackage(clone.clonePackageName) },
            formatSuccess = { res ->
                when {
                    res.succeeded -> {
                        val modeTag = if (res.executionMode == InstallMode.SHIZUKU_SILENT) "Shizuku 静默" else "系统卸载"
                        "已卸载「${res.displayName}」（$modeTag）"
                    }
                    res.cancelled ->
                        "已取消卸载「${res.displayName}」"
                    else ->
                        "「${res.displayName}」未完成卸载：${res.errorMessage ?: "已取消"}"
                }
            },
        )
    }

    private fun startGroupUninstall(group: InstalledCloneGroup) {
        runLifecycleTask(
            label = "整组卸载",
            title = "正在批量卸载「${group.sourceDisplayName}」名下 ${group.clones.size} 个分身…",
            detail = "正版源应用将完好保留…",
            indeterminate = false,
            maxProgress = group.clones.size * 100,
            errorPrefix = "整组批量卸载失败",
            onBeforeReload = { batch ->
                batch.items.forEach { iconLoader.invalidatePackage(it.clonePackageName) }
            },
            block = {
                orchestrator.uninstallClonesForSource(
                    sourcePackageName = group.sourcePackageName,
                    onProgress = { progress ->
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                renderLifecycleProgress(group.sourceDisplayName, progress)
                            }
                        }
                    },
                )
            },
            formatSuccess = { batch ->
                val modeDesc = formatBatchMode(batch.executionModeUsed, batch.fellBackToSystemUninstaller)
                when {
                    batch.uncompletedCount == 0 ->
                        "已批量卸载「${group.sourceDisplayName}」全部 ${batch.succeededCount} 个分身（$modeDesc）"
                    batch.cancelled ->
                        "已取消「${group.sourceDisplayName}」整组卸载：已卸载 ${batch.succeededCount} 个，剩余未卸载 ${batch.uncompletedCount} 个（$modeDesc）"
                    else ->
                        "「${group.sourceDisplayName}」整组卸载完成：成功 ${batch.succeededCount} 个，未完成 ${batch.uncompletedCount} 个（$modeDesc）"
                }
            },
        )
    }

    private fun openBatchCreateDialog(item: SourceAppCatalogItem) {
        if (!item.canCreateClone) return
        openBatchCreateForSource(
            source = RequiredPackage(item.packageName, item.displayName),
            cachedCatalogItem = item,
        )
    }

    private fun openBatchCreateForSource(
        source: RequiredPackage,
        cachedCatalogItem: SourceAppCatalogItem?,
    ) {
        guardAndPrepareOnIo(
            requirement = PackagePresenceRequirement.AllRequired(listOf(source)),
            prepareOnIo = {
                val catalogItem = cachedCatalogItem
                    ?: orchestrator.loadWorkspaceSnapshot()
                        .sourceApps
                        .firstOrNull { it.packageName == source.packageName }
                val occupiedSlots = if (catalogItem != null && catalogItem.canCreateClone) {
                    orchestrator.findOccupiedSlots(catalogItem.packageName)
                } else {
                    emptySet()
                }
                catalogItem to occupiedSlots
            },
            onReady = { (catalogItem, occupiedSlots) ->
                if (catalogItem == null || !catalogItem.canCreateClone) {
                    val reason = catalogItem?.incompatibilityReason ?: "正版源应用未安装或暂不支持创建分身"
                    Toast.makeText(this@MainActivity, reason, Toast.LENGTH_SHORT).show()
                    return@guardAndPrepareOnIo
                }
                BatchCreateDialogHelper.show(
                    activity = this@MainActivity,
                    packageManager = packageManager,
                    item = catalogItem,
                    occupiedSlots = occupiedSlots,
                    installMode = orchestrator.currentInstallMode(),
                    onConfirm = { count, remark -> startBatchCreation(catalogItem, count, remark) },
                )
            },
        )
    }

    private fun startBatchCreation(
        item: SourceAppCatalogItem,
        count: Int,
        remark: String?,
    ) {
        if (busyOperationLabel != null) return
        busySourcePackageName = item.packageName
        runLifecycleTask(
            label = "批量创建",
            title = "正在为「${item.displayName}」批量创建 $count 个分身实例…",
            detail = "正在分配递增分身槽位并准备桌面角标图标…",
            indeterminate = false,
            maxProgress = count * 100,
            errorPrefix = "批量创建分身失败",
            block = {
                orchestrator.createClonesBatch(
                    request = BatchCloneRequest(
                        sourcePackageName = item.packageName,
                        count = count,
                        remark = remark,
                    ),
                    onProgress = { progress ->
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                renderBatchProgress(item.displayName, progress)
                            }
                        }
                    },
                )
            },
            onFinished = { busySourcePackageName = null },
            onBeforeReload = { batch ->
                batch.items.forEach { iconLoader.invalidatePackage(it.clonePackageName) }
                if (batch.succeededCount > 0) {
                    activeTab = HomeTab.INSTALLED_CLONES
                    renderTabChrome()
                }
            },
            formatSuccess = { batch ->
                val modeDesc = formatBatchMode(batch.installModeUsed, batch.fellBackToSystemInstaller)
                when {
                    batch.uncompletedCount == 0 ->
                        "已完成 ${batch.succeededCount}/${batch.requestedCount} 个「${item.displayName}」分身创建（$modeDesc，槽位 ${batch.allocatedSlots.joinToString("、") { "#$it" }}）"
                    batch.cancelled ->
                        "已取消「${item.displayName}」批量创建：成功 ${batch.succeededCount} 个，未完成 ${batch.uncompletedCount} 个（$modeDesc）"
                    else -> {
                        val firstError = batch.items.firstOrNull { !it.installSucceeded }?.errorMessage
                        val detail = if (!firstError.isNullOrBlank()) "：$firstError" else ""
                        "「${item.displayName}」批量完成：成功 ${batch.succeededCount} 个，未完成 ${batch.uncompletedCount} 个（$modeDesc）$detail"
                    }
                }
            },
            formatFailure = { err ->
                when (err) {
                    is IncompatibleSourceAppException -> err.message ?: "该源应用架构不兼容"
                    else -> "批量创建分身失败：${err.message ?: err.javaClass.simpleName}"
                }
            },
        )
    }

    private fun <T> runLifecycleTask(
        label: String,
        title: String,
        detail: String,
        indeterminate: Boolean,
        maxProgress: Int = 100,
        errorPrefix: String,
        block: () -> T,
        onFinished: () -> Unit = {},
        onBeforeReload: (T) -> Unit = {},
        formatSuccess: (T) -> String,
        formatFailure: (Throwable) -> String = { err -> "$errorPrefix：${err.message ?: err.javaClass.simpleName}" },
    ) {
        if (busyOperationLabel != null) return
        setBusyState(
            label = label,
            title = title,
            detail = detail,
            indeterminate = indeterminate,
            maxProgress = maxProgress,
        )

        loadStateJob?.cancel()
        foregroundBroadcastSyncJob?.cancel()
        isManualRefreshing = false
        updateSwipeRefreshState()
        lifecycleScope.launch {
            var opCompleted = false
            try {
                val execution = withContext(Dispatchers.IO) {
                    workspaceCoordinator.executeOperationAndRefresh {
                        runInterruptible { block() }
                    }
                }
                opCompleted = true
                if (isFinishing || isDestroyed) return@launch
                onFinished()
                execution.result.fold(
                    onSuccess = { value ->
                        completeLifecycleTask(
                            summary = formatSuccess(value),
                            refreshedSnapshot = execution.refreshedSnapshot,
                            beforeReload = { onBeforeReload(value) },
                        )
                    },
                    onFailure = { err ->
                        completeLifecycleTask(
                            summary = formatFailure(err),
                            refreshedSnapshot = execution.refreshedSnapshot,
                        )
                    },
                )
            } catch (ce: CancellationException) {
                if (!opCompleted) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        runCatching { workspaceCoordinator.forceFullRefresh() }
                    }
                }
                throw ce
            } finally {
                if (!isFinishing && !isDestroyed && busyOperationLabel != null) {
                    onFinished()
                    clearBusyState()
                }
            }
        }
    }

    private fun completeLifecycleTask(
        summary: String,
        refreshedSnapshot: ManagerWorkspaceSnapshot?,
        beforeReload: () -> Unit = {},
    ) {
        beforeReload()
        recentOperationBanner = summary
        clearBusyState(refreshList = refreshedSnapshot == null)
        if (refreshedSnapshot != null) {
            applyLoadedSnapshot(refreshedSnapshot, statusBannerOverride = summary)
        }
        updateStatusBar(summary)
        Toast.makeText(this, summary, Toast.LENGTH_LONG).show()
        if (refreshedSnapshot == null) {
            reloadLiveWorkspaceSnapshot(statusBannerOverride = summary)
        }
    }

    private fun setBusyState(
        label: String,
        title: String,
        detail: String,
        indeterminate: Boolean,
        maxProgress: Int = 100,
    ) {
        busyOperationLabel = label
        isManualRefreshing = false
        updateSwipeRefreshState()
        applyCurrentTabFilter()
        layoutBatchProgress.visibility = View.VISIBLE
        pbBatchProgress.isIndeterminate = indeterminate
        if (!indeterminate) {
            pbBatchProgress.max = maxProgress.coerceAtLeast(1)
            pbBatchProgress.progress = 0
        }
        tvBatchProgressTitle.text = title
        tvBatchProgressDetail.text = detail
        updateStatusBar(title)
    }

    private fun clearBusyState(refreshList: Boolean = true) {
        busyOperationLabel = null
        updateSwipeRefreshState()
        pbBatchProgress.isIndeterminate = false
        layoutBatchProgress.visibility = View.GONE
        updateShizukuStatusUi()
        if (refreshList) {
            applyCurrentTabFilter()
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
        pbBatchProgress.isIndeterminate = false
        pbBatchProgress.max = progress.totalCount * 100
        pbBatchProgress.progress = overallProgress
        tvBatchProgressTitle.text =
            "批量创建「$sourceDisplayName」(${progress.currentIndex}/${progress.totalCount}) · $modeTag"
        tvBatchProgressDetail.text = progress.message
        updateStatusBar(progress.message)
    }

    private fun renderLifecycleProgress(sourceDisplayName: String, progress: BatchLifecycleProgress) {
        val opLabel = when (progress.operation) {
            BatchLifecycleOperation.OVERLAY_UPGRADE -> "无损覆盖升级"
            BatchLifecycleOperation.UNINSTALL -> "整组批量卸载"
        }
        val modeTag = if (progress.installMode == InstallMode.SHIZUKU_SILENT) "Shizuku 静默" else "系统确认"
        val stageWeight = when (progress.stage) {
            BatchLifecycleStage.PROCESSING -> 50
            BatchLifecycleStage.COMPLETED_ITEM, BatchLifecycleStage.FAILED_ITEM -> 100
        }
        val overallProgress = ((progress.currentIndex - 1) * 100 + stageWeight).coerceIn(0, progress.totalCount * 100)
        pbBatchProgress.isIndeterminate = false
        pbBatchProgress.max = progress.totalCount * 100
        pbBatchProgress.progress = overallProgress
        tvBatchProgressTitle.text =
            "$opLabel「$sourceDisplayName」(${progress.currentIndex}/${progress.totalCount}) · $modeTag"
        tvBatchProgressDetail.text = progress.message
        updateStatusBar(progress.message)
    }

    private fun formatBatchMode(mode: InstallMode, fellBack: Boolean): String = when {
        fellBack -> "Shizuku 静默（中途已平滑回退系统确认）"
        mode == InstallMode.SHIZUKU_SILENT -> "Shizuku 静默队列"
        else -> "系统标准确认"
    }

    private class SourceAppAdapter(
        private val iconLoader: AndroidAppIconLoader,
        private val onCreateClick: (SourceAppCatalogItem) -> Unit,
    ) : ListAdapter<SourceAppCatalogItem, SourceAppAdapter.ViewHolder>(SourceDiffCallback) {

        private var busyPackage: String? = null
        private var anyBusy: Boolean = false
        private var lastIconRevision: Long = -1L

        fun submit(
            newItems: List<SourceAppCatalogItem>,
            busyPackageName: String?,
            globalBusy: Boolean,
            iconRevision: Long,
        ) {
            val stateChanged = busyPackage != busyPackageName ||
                anyBusy != globalBusy ||
                lastIconRevision != iconRevision
            busyPackage = busyPackageName
            anyBusy = globalBusy
            lastIconRevision = iconRevision

            submitList(newItems) {
                if (stateChanged && itemCount > 0) {
                    notifyItemRangeChanged(0, itemCount, PAYLOAD_SOURCE_STATE)
                }
            }
            if (stateChanged && newItems == currentList && itemCount > 0) {
                notifyItemRangeChanged(0, itemCount, PAYLOAD_SOURCE_STATE)
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_source_app, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int, payloads: MutableList<Any>) {
            if (payloads.isEmpty()) {
                super.onBindViewHolder(holder, position, payloads)
                return
            }
            val item = getItem(position)
            iconLoader.bind(holder.ivAppIcon, item.packageName)
            bindAction(holder, item)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = getItem(position)
            holder.tvAppName.text = item.displayName
            val splitTag = if (item.splitApkCount > 0) " · Split(${item.splitApkCount + 1})" else ""
            holder.tvPackageInfo.text = "${item.packageName} · v${item.versionName}$splitTag"

            iconLoader.bind(holder.ivAppIcon, item.packageName)

            if (item.installedCloneCount > 0) {
                holder.tvInstalledClonesBadge.visibility = View.VISIBLE
                holder.tvInstalledClonesBadge.text = "已装 ${item.installedCloneCount} 个分身"
            } else {
                holder.tvInstalledClonesBadge.visibility = View.GONE
            }

            bindAction(holder, item)
        }

        private fun bindAction(holder: ViewHolder, item: SourceAppCatalogItem) {
            if (item.canCreateClone) {
                holder.tvWarning.visibility = View.GONE
                val isBusy = busyPackage == item.packageName
                holder.btnCreate.isEnabled = !anyBusy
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

        override fun onViewRecycled(holder: ViewHolder) {
            iconLoader.cancel(holder.ivAppIcon)
            super.onViewRecycled(holder)
        }

        class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val ivAppIcon: ImageView = view.findViewById(R.id.ivAppIcon)
            val tvAppName: TextView = view.findViewById(R.id.tvAppName)
            val tvPackageInfo: TextView = view.findViewById(R.id.tvPackageInfo)
            val tvInstalledClonesBadge: TextView = view.findViewById(R.id.tvInstalledClonesBadge)
            val tvWarning: TextView = view.findViewById(R.id.tvCompatibilityWarning)
            val btnCreate: TextView = view.findViewById(R.id.btnCreateClone)
        }

        private object SourceDiffCallback : DiffUtil.ItemCallback<SourceAppCatalogItem>() {
            override fun areItemsTheSame(
                oldItem: SourceAppCatalogItem,
                newItem: SourceAppCatalogItem,
            ): Boolean = oldItem.packageName == newItem.packageName

            override fun areContentsTheSame(
                oldItem: SourceAppCatalogItem,
                newItem: SourceAppCatalogItem,
            ): Boolean = oldItem == newItem
        }

        companion object {
            private const val PAYLOAD_SOURCE_STATE = "source_state"
        }
    }

    companion object {
        private const val TAG = "InfiniteClonerCache"
        private const val SHIZUKU_PERMISSION_REQUEST_CODE = 1005
        private const val FOREGROUND_BROADCAST_DEBOUNCE_MS = 350L
    }
}
