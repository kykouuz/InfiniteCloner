package com.infinitecloner.manager

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.infinitecloner.core.clone.CloneVersionSyncStatus
import com.infinitecloner.core.clone.InstalledCloneGroup
import com.infinitecloner.core.clone.InstalledCloneInfo

internal interface CloneGroupActions {
    fun onAddClone(group: InstalledCloneGroup)
    fun onUpgradeGroup(group: InstalledCloneGroup)
    fun onUninstallGroup(group: InstalledCloneGroup)
    fun onLaunchClone(clone: InstalledCloneInfo)
    fun onOpenKeepAlive(clone: InstalledCloneInfo)
    fun onEditRemark(clone: InstalledCloneInfo)
    fun onResetDevice(clone: InstalledCloneInfo)
    fun onUninstallClone(clone: InstalledCloneInfo)
}

internal class InstalledCloneGroupAdapter(
    private val iconLoader: AndroidAppIconLoader,
    private val actions: CloneGroupActions,
) : RecyclerView.Adapter<InstalledCloneGroupAdapter.GroupViewHolder>() {

    private var groups: List<InstalledCloneGroup> = emptyList()
    private var busy: Boolean = false
    private var lastIconRevision: Long = -1L

    fun submit(newGroups: List<InstalledCloneGroup>, isBusy: Boolean, iconRevision: Long) {
        if (groups == newGroups && busy == isBusy && lastIconRevision == iconRevision) return
        groups = newGroups
        busy = isBusy
        lastIconRevision = iconRevision
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GroupViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_clone_group, parent, false)
        return GroupViewHolder(view)
    }

    override fun getItemCount(): Int = groups.size

    override fun onBindViewHolder(holder: GroupViewHolder, position: Int) {
        val group = groups[position]
        holder.tvSourceName.text = group.sourceDisplayName

        val versionPart = if (group.isSourceInstalled) {
            "正版 v${group.sourceVersionName.orEmpty()}"
        } else {
            "正版未安装"
        }
        holder.tvMeta.text = "$versionPart · 共 ${group.clones.size} 个分身 · ${group.sourcePackageName}"

        val primaryIconPkg = if (group.isSourceInstalled) {
            group.sourcePackageName
        } else {
            group.clones.firstOrNull()?.clonePackageName ?: group.sourcePackageName
        }
        val fallbackIconPkg = if (group.isSourceInstalled) {
            group.clones.firstOrNull()?.clonePackageName
        } else {
            null
        }
        iconLoader.bind(
            imageView = holder.ivSourceIcon,
            primaryPackageName = primaryIconPkg,
            fallbackPackageName = fallbackIconPkg,
        )

        holder.btnAddClone.isEnabled = !busy && group.isSourceInstalled
        holder.btnAddClone.setOnClickListener { actions.onAddClone(group) }

        holder.btnUninstallAll.isEnabled = !busy && group.clones.isNotEmpty()
        holder.btnUninstallAll.setOnClickListener { actions.onUninstallGroup(group) }

        if (!group.isSourceInstalled) {
            holder.tvSourceMissing.visibility = View.VISIBLE
            holder.tvSourceMissing.text =
                "正版源应用「${group.sourceDisplayName}」当前未安装，分身本地数据与虚拟设备档案仍完整保留，请重装正版源应用后启动。"
            holder.layoutUpgradeBanner.visibility = View.GONE
        } else {
            holder.tvSourceMissing.visibility = View.GONE
            if (group.needsOverlayUpgrade) {
                holder.layoutUpgradeBanner.visibility = View.VISIBLE
                holder.layoutUpgradeBanner.setBackgroundResource(R.drawable.bg_banner_amber)
                holder.tvUpgradeHint.setTextColor(0xFF92400E.toInt())
                val addedPermCount = group.clones.flatMap { it.addedPermissions }.distinct().size
                val hasNewFgs = group.clones.any { it.addedForegroundServiceTypes != 0 }
                val reason = when {
                    addedPermCount > 0 && hasNewFgs -> "新增 $addedPermCount 项权限与前台服务声明"
                    addedPermCount > 0 -> "新增 $addedPermCount 项系统权限声明"
                    hasNewFgs -> "新增前台服务类型声明"
                    else -> "大版本核心声明待同步"
                }
                holder.tvUpgradeHint.text =
                    "版本待同步：正版已更新至 v${group.sourceVersionName.orEmpty()}（$reason），建议一键无损覆盖升级 ${group.clones.size} 个分身"
                holder.btnOverlayUpgrade.isEnabled = !busy
                holder.btnOverlayUpgrade.setOnClickListener { actions.onUpgradeGroup(group) }
            } else if (group.hasVersionUpdate) {
                holder.layoutUpgradeBanner.visibility = View.VISIBLE
                holder.layoutUpgradeBanner.setBackgroundResource(R.drawable.bg_banner_info)
                holder.tvUpgradeHint.setTextColor(0xFF1E3A8A.toInt())
                holder.tvUpgradeHint.text =
                    "正版已更新至 v${group.sourceVersionName.orEmpty()}（常规更新自动热加载，也可一键同步壳版本）"
                holder.btnOverlayUpgrade.isEnabled = !busy
                holder.btnOverlayUpgrade.setOnClickListener { actions.onUpgradeGroup(group) }
            } else {
                holder.layoutUpgradeBanner.visibility = View.GONE
            }
        }

        val inflater = LayoutInflater.from(holder.itemView.context)
        cancelChildCloneIcons(holder.clonesContainer)
        holder.clonesContainer.removeAllViews()
        group.clones.forEachIndexed { idx, clone ->
            val row = inflater.inflate(R.layout.item_installed_clone, holder.clonesContainer, false)
            bindCloneRow(row, clone, group.isSourceInstalled, isLast = idx == group.clones.lastIndex)
            holder.clonesContainer.addView(row)
        }
    }

    override fun onViewRecycled(holder: GroupViewHolder) {
        iconLoader.cancel(holder.ivSourceIcon)
        cancelChildCloneIcons(holder.clonesContainer)
        super.onViewRecycled(holder)
    }

    private fun cancelChildCloneIcons(container: LinearLayout) {
        for (i in 0 until container.childCount) {
            container.getChildAt(i)?.findViewById<ImageView>(R.id.ivCloneIcon)?.let(iconLoader::cancel)
        }
    }

    private fun bindCloneRow(
        row: View,
        clone: InstalledCloneInfo,
        isSourceInstalled: Boolean,
        isLast: Boolean,
    ) {
        val ivIcon = row.findViewById<ImageView>(R.id.ivCloneIcon)
        val tvSlot = row.findViewById<TextView>(R.id.tvCloneSlotBadge)
        val tvName = row.findViewById<TextView>(R.id.tvCloneDisplayName)
        val tvProfile = row.findViewById<TextView>(R.id.tvCloneProfileDigest)
        val tvSync = row.findViewById<TextView>(R.id.tvCloneSyncStatus)
        val btnLaunch = row.findViewById<TextView>(R.id.btnCloneLaunch)
        val btnKeepAlive = row.findViewById<TextView>(R.id.btnCloneKeepAlive)
        val btnRemark = row.findViewById<TextView>(R.id.btnCloneRemark)
        val btnReset = row.findViewById<TextView>(R.id.btnCloneReset)
        val btnUninstall = row.findViewById<TextView>(R.id.btnCloneUninstall)
        val divider = row.findViewById<View>(R.id.viewCloneDivider)

        iconLoader.bind(
            imageView = ivIcon,
            primaryPackageName = clone.clonePackageName,
        )

        tvSlot.text = "槽位 #${clone.slotNumber}"
        val remarkSuffix = clone.remark?.takeIf { it.isNotBlank() && it != clone.displayName }?.let { "（备注：$it）" }.orEmpty()
        tvName.text = "${clone.displayName}$remarkSuffix"
        tvProfile.text = "虚拟设备 · ${clone.profileDigest}"

        when (clone.syncStatus) {
            CloneVersionSyncStatus.SYNCED -> {
                tvSync.text = "版本同步：已同步 v${clone.currentSourceVersionName.orEmpty()}"
                tvSync.setTextColor(0xFF065F46.toInt())
            }
            CloneVersionSyncStatus.AUTO_HOT_SYNCED -> {
                tvSync.text = "版本同步：已自动热加载新版 v${clone.currentSourceVersionName.orEmpty()}"
                tvSync.setTextColor(0xFF1D4ED8.toInt())
            }
            CloneVersionSyncStatus.NEEDS_OVERLAY_UPGRADE -> {
                val permCount = clone.addedPermissions.size
                tvSync.text = if (permCount > 0) {
                    "版本待同步：源应用新增 $permCount 项权限/声明，建议无损覆盖升级"
                } else {
                    "版本待同步：源应用新增核心声明，建议无损覆盖升级"
                }
                tvSync.setTextColor(0xFFB45309.toInt())
            }
            CloneVersionSyncStatus.SOURCE_MISSING -> {
                tvSync.text = "源应用未安装（分身本地数据已保留）"
                tvSync.setTextColor(0xFFB91C1C.toInt())
            }
        }

        btnLaunch.isEnabled = !busy
        btnLaunch.setOnClickListener { actions.onLaunchClone(clone) }

        btnKeepAlive.isEnabled = !busy
        btnKeepAlive.setOnClickListener { actions.onOpenKeepAlive(clone) }

        btnRemark.isEnabled = !busy && isSourceInstalled
        btnRemark.setOnClickListener { actions.onEditRemark(clone) }

        btnReset.isEnabled = !busy && isSourceInstalled
        btnReset.setOnClickListener { actions.onResetDevice(clone) }

        btnUninstall.isEnabled = !busy
        btnUninstall.setOnClickListener { actions.onUninstallClone(clone) }

        divider.visibility = if (isLast) View.GONE else View.VISIBLE
    }

    class GroupViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val ivSourceIcon: ImageView = view.findViewById(R.id.ivGroupSourceIcon)
        val tvSourceName: TextView = view.findViewById(R.id.tvGroupSourceName)
        val tvMeta: TextView = view.findViewById(R.id.tvGroupMeta)
        val btnAddClone: TextView = view.findViewById(R.id.btnGroupAddClone)
        val btnUninstallAll: TextView = view.findViewById(R.id.btnGroupUninstallAll)
        val tvSourceMissing: TextView = view.findViewById(R.id.tvGroupSourceMissing)
        val layoutUpgradeBanner: LinearLayout = view.findViewById(R.id.layoutGroupUpgradeBanner)
        val tvUpgradeHint: TextView = view.findViewById(R.id.tvGroupUpgradeHint)
        val btnOverlayUpgrade: TextView = view.findViewById(R.id.btnGroupOverlayUpgrade)
        val clonesContainer: LinearLayout = view.findViewById(R.id.layoutGroupClonesContainer)
    }
}
