package com.infinitecloner.manager

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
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
) : ListAdapter<InstalledCloneGroup, InstalledCloneGroupAdapter.GroupViewHolder>(GroupDiffCallback) {

    private var busy: Boolean = false
    private var lastIconRevision: Long = -1L
    private val collapsedPackages = mutableSetOf<String>()

    fun submit(newGroups: List<InstalledCloneGroup>, isBusy: Boolean, iconRevision: Long) {
        val stateChanged = busy != isBusy || lastIconRevision != iconRevision
        busy = isBusy
        lastIconRevision = iconRevision

        // Prune collapsed state for removed groups so re-adding a source later starts expanded.
        val currentKeys = newGroups.mapTo(mutableSetOf()) { it.sourcePackageName }
        collapsedPackages.retainAll(currentKeys)

        submitList(newGroups) {
            if (stateChanged && itemCount > 0) {
                notifyItemRangeChanged(0, itemCount, PAYLOAD_STATE)
            }
        }
        if (stateChanged && newGroups == currentList && itemCount > 0) {
            notifyItemRangeChanged(0, itemCount, PAYLOAD_STATE)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GroupViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_clone_group, parent, false)
        return GroupViewHolder(view)
    }

    override fun onBindViewHolder(
        holder: GroupViewHolder,
        position: Int,
        payloads: MutableList<Any>,
    ) {
        if (payloads.isEmpty()) {
            super.onBindViewHolder(holder, position, payloads)
            return
        }
        val group = getItem(position)
        bindActionStates(holder, group)
        if (payloads.contains(PAYLOAD_STATE)) {
            bindIcons(holder, group)
            bindCloneRows(holder, group, isExpanded = group.sourcePackageName !in collapsedPackages)
        }
    }

    override fun onBindViewHolder(holder: GroupViewHolder, position: Int) {
        val group = getItem(position)
        val isExpanded = group.sourcePackageName !in collapsedPackages

        holder.tvSourceName.text = group.sourceDisplayName
        holder.tvCountPill.text = group.clones.size.toString()

        val versionPart = if (group.isSourceInstalled) {
            "正版 v${group.sourceVersionName.orEmpty()}"
        } else {
            "正版未安装"
        }
        holder.tvMeta.text = "$versionPart · ${group.sourcePackageName}"

        bindIcons(holder, group)
        bindActionStates(holder, group)

        holder.btnAddClone.setOnClickListener { actions.onAddClone(group) }
        holder.btnMore.setOnClickListener { anchor ->
            showGroupOverflowMenu(anchor, group)
        }

        holder.layoutGroupHeader.setOnClickListener {
            val pkg = group.sourcePackageName
            if (!collapsedPackages.add(pkg)) {
                collapsedPackages.remove(pkg)
            }
            val nowExpanded = pkg !in collapsedPackages
            applyExpandedChrome(holder, nowExpanded, group)
            if (nowExpanded) {
                bindCloneRows(holder, group, isExpanded = true)
            }
        }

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
                holder.btnOverlayUpgrade.setOnClickListener { actions.onUpgradeGroup(group) }
            } else if (group.hasVersionUpdate) {
                holder.layoutUpgradeBanner.visibility = View.VISIBLE
                holder.layoutUpgradeBanner.setBackgroundResource(R.drawable.bg_banner_info)
                holder.tvUpgradeHint.setTextColor(0xFF1E3A8A.toInt())
                holder.tvUpgradeHint.text =
                    "正版已更新至 v${group.sourceVersionName.orEmpty()}（常规更新自动热加载，也可一键同步壳版本）"
                holder.btnOverlayUpgrade.setOnClickListener { actions.onUpgradeGroup(group) }
            } else {
                holder.layoutUpgradeBanner.visibility = View.GONE
            }
        }

        applyExpandedChrome(holder, isExpanded, group)
        bindCloneRows(holder, group, isExpanded)
    }

    override fun onViewRecycled(holder: GroupViewHolder) {
        iconLoader.cancel(holder.ivSourceIcon)
        cancelChildCloneIcons(holder.clonesContainer)
        super.onViewRecycled(holder)
    }

    private fun bindIcons(holder: GroupViewHolder, group: InstalledCloneGroup) {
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
    }

    private fun bindActionStates(holder: GroupViewHolder, group: InstalledCloneGroup) {
        holder.btnAddClone.isEnabled = !busy && group.isSourceInstalled
        holder.btnMore.isEnabled = !busy && group.clones.isNotEmpty()
        holder.btnMore.alpha = if (holder.btnMore.isEnabled) 1f else 0.4f
        holder.btnOverlayUpgrade.isEnabled = !busy
    }

    private fun applyExpandedChrome(
        holder: GroupViewHolder,
        isExpanded: Boolean,
        group: InstalledCloneGroup,
    ) {
        holder.ivGroupChevron.animate().rotation(if (isExpanded) 0f else -90f).setDuration(150L).start()
        holder.tvMeta.visibility = if (isExpanded) View.VISIBLE else View.GONE
        holder.viewHeaderDivider.visibility = if (isExpanded && group.clones.isNotEmpty()) View.VISIBLE else View.GONE
        holder.clonesContainer.visibility = if (isExpanded) View.VISIBLE else View.GONE
    }

    private fun showGroupOverflowMenu(anchor: View, group: InstalledCloneGroup) {
        val popup = PopupMenu(anchor.context, anchor)
        popup.menu.add(0, MENU_ID_UNINSTALL_GROUP, 0, anchor.context.getString(R.string.action_group_uninstall))
        popup.setOnMenuItemClickListener { item ->
            if (item.itemId == MENU_ID_UNINSTALL_GROUP) {
                actions.onUninstallGroup(group)
                true
            } else {
                false
            }
        }
        popup.show()
    }

    private fun cancelChildCloneIcons(container: LinearLayout) {
        for (i in 0 until container.childCount) {
            container.getChildAt(i)?.findViewById<ImageView>(R.id.ivCloneIcon)?.let(iconLoader::cancel)
        }
    }

    private fun bindCloneRows(
        holder: GroupViewHolder,
        group: InstalledCloneGroup,
        isExpanded: Boolean,
    ) {
        val container = holder.clonesContainer
        if (!isExpanded) {
            cancelChildCloneIcons(container)
            return
        }

        val inflater = LayoutInflater.from(container.context)
        val needed = group.clones.size
        // Reuse existing inflated child views instead of tearing down and re-inflating every bind.
        while (container.childCount > needed) {
            val lastIdx = container.childCount - 1
            container.getChildAt(lastIdx)?.findViewById<ImageView>(R.id.ivCloneIcon)?.let(iconLoader::cancel)
            container.removeViewAt(lastIdx)
        }
        while (container.childCount < needed) {
            val row = inflater.inflate(R.layout.item_installed_clone, container, false)
            container.addView(row)
        }

        group.clones.forEachIndexed { idx, clone ->
            bindCloneRow(
                row = container.getChildAt(idx),
                clone = clone,
                isSourceInstalled = group.isSourceInstalled,
                isLast = idx == group.clones.lastIndex,
            )
        }
    }

    private fun bindCloneRow(
        row: View,
        clone: InstalledCloneInfo,
        isSourceInstalled: Boolean,
        isLast: Boolean,
    ) {
        val ivIcon = row.findViewById<ImageView>(R.id.ivCloneIcon)
        val tvName = row.findViewById<TextView>(R.id.tvCloneDisplayName)
        val tvProfile = row.findViewById<TextView>(R.id.tvCloneProfileDigest)
        val btnLaunch = row.findViewById<TextView>(R.id.btnCloneLaunch)
        val btnMore = row.findViewById<ImageButton>(R.id.btnCloneMore)
        val divider = row.findViewById<View>(R.id.viewCloneDivider)

        iconLoader.bind(
            imageView = ivIcon,
            primaryPackageName = clone.clonePackageName,
        )

        val preferredName = clone.remark?.takeIf { it.isNotBlank() } ?: clone.displayName
        tvName.text = preferredName

        val syncSummary = when (clone.syncStatus) {
            CloneVersionSyncStatus.SYNCED -> "已同步"
            CloneVersionSyncStatus.AUTO_HOT_SYNCED -> "已热加载新版"
            CloneVersionSyncStatus.NEEDS_OVERLAY_UPGRADE -> "待覆盖升级"
            CloneVersionSyncStatus.SOURCE_MISSING -> "源应用未安装"
        }
        val cleanDigest = clone.profileDigest.substringBefore(" · ").trim()
        tvProfile.text = "$cleanDigest  •  $syncSummary"
        tvProfile.setTextColor(
            when (clone.syncStatus) {
                CloneVersionSyncStatus.NEEDS_OVERLAY_UPGRADE -> 0xFFB45309.toInt()
                CloneVersionSyncStatus.SOURCE_MISSING -> 0xFFB91C1C.toInt()
                CloneVersionSyncStatus.AUTO_HOT_SYNCED -> 0xFF1D4ED8.toInt()
                CloneVersionSyncStatus.SYNCED -> 0xFF64748B.toInt()
            },
        )

        btnLaunch.isEnabled = !busy
        btnLaunch.setOnClickListener { actions.onLaunchClone(clone) }

        btnMore.isEnabled = !busy
        btnMore.alpha = if (!busy) 1f else 0.4f
        btnMore.setOnClickListener {
            showCloneActionsSheet(row.context, clone, isSourceInstalled)
        }

        divider.visibility = if (isLast) View.GONE else View.VISIBLE
    }

    private fun showCloneActionsSheet(
        context: Context,
        clone: InstalledCloneInfo,
        isSourceInstalled: Boolean,
    ) {
        val dialog = BottomSheetDialog(context)
        val sheetView = LayoutInflater.from(context).inflate(R.layout.dialog_clone_actions_sheet, null)
        dialog.setContentView(sheetView)
        dialog.window?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            ?.background = ColorDrawable(Color.TRANSPARENT)

        val ivIcon = sheetView.findViewById<ImageView>(R.id.ivSheetCloneIcon)
        val tvTitle = sheetView.findViewById<TextView>(R.id.tvSheetCloneTitle)
        val tvMeta = sheetView.findViewById<TextView>(R.id.tvSheetCloneMeta)
        val btnKeepAlive = sheetView.findViewById<TextView>(R.id.btnSheetKeepAlive)
        val btnRemark = sheetView.findViewById<TextView>(R.id.btnSheetRemark)
        val btnReset = sheetView.findViewById<TextView>(R.id.btnSheetReset)
        val btnUninstall = sheetView.findViewById<TextView>(R.id.btnSheetUninstall)

        iconLoader.bind(ivIcon, primaryPackageName = clone.clonePackageName)
        tvTitle.text = clone.remark?.takeIf { it.isNotBlank() } ?: clone.displayName
        tvMeta.text = "槽位 #${clone.slotNumber} · ${clone.profileDigest}"

        btnRemark.isEnabled = isSourceInstalled
        btnRemark.alpha = if (isSourceInstalled) 1f else 0.4f
        btnReset.isEnabled = isSourceInstalled
        btnReset.alpha = if (isSourceInstalled) 1f else 0.4f

        btnKeepAlive.setOnClickListener {
            dialog.dismiss()
            actions.onOpenKeepAlive(clone)
        }
        btnRemark.setOnClickListener {
            dialog.dismiss()
            actions.onEditRemark(clone)
        }
        btnReset.setOnClickListener {
            dialog.dismiss()
            actions.onResetDevice(clone)
        }
        btnUninstall.setOnClickListener {
            dialog.dismiss()
            actions.onUninstallClone(clone)
        }

        dialog.setOnDismissListener {
            iconLoader.cancel(ivIcon)
        }
        dialog.show()
    }

    class GroupViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val layoutGroupHeader: LinearLayout = view.findViewById(R.id.layoutGroupHeader)
        val ivSourceIcon: ImageView = view.findViewById(R.id.ivGroupSourceIcon)
        val tvSourceName: TextView = view.findViewById(R.id.tvGroupSourceName)
        val tvCountPill: TextView = view.findViewById(R.id.tvGroupCountPill)
        val ivGroupChevron: ImageView = view.findViewById(R.id.ivGroupChevron)
        val tvMeta: TextView = view.findViewById(R.id.tvGroupMeta)
        val btnAddClone: TextView = view.findViewById(R.id.btnGroupAddClone)
        val btnMore: ImageButton = view.findViewById(R.id.btnGroupMore)
        val tvSourceMissing: TextView = view.findViewById(R.id.tvGroupSourceMissing)
        val layoutUpgradeBanner: LinearLayout = view.findViewById(R.id.layoutGroupUpgradeBanner)
        val tvUpgradeHint: TextView = view.findViewById(R.id.tvGroupUpgradeHint)
        val btnOverlayUpgrade: TextView = view.findViewById(R.id.btnGroupOverlayUpgrade)
        val viewHeaderDivider: View = view.findViewById(R.id.viewGroupHeaderDivider)
        val clonesContainer: LinearLayout = view.findViewById(R.id.layoutGroupClonesContainer)
    }

    private object GroupDiffCallback : DiffUtil.ItemCallback<InstalledCloneGroup>() {
        override fun areItemsTheSame(
            oldItem: InstalledCloneGroup,
            newItem: InstalledCloneGroup,
        ): Boolean = oldItem.sourcePackageName == newItem.sourcePackageName

        override fun areContentsTheSame(
            oldItem: InstalledCloneGroup,
            newItem: InstalledCloneGroup,
        ): Boolean = oldItem == newItem
    }

    companion object {
        private const val MENU_ID_UNINSTALL_GROUP = 1
        private const val PAYLOAD_STATE = "state"
    }
}
