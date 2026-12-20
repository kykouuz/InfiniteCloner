package com.infinitecloner.manager

import android.app.Activity
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.infinitecloner.core.clone.CloneOrchestrator
import com.infinitecloner.core.clone.InstallMode
import com.infinitecloner.core.clone.SourceAppCatalogItem

internal object BatchCreateDialogHelper {

    fun show(
        activity: Activity,
        iconLoader: AndroidAppIconLoader,
        item: SourceAppCatalogItem,
        occupiedSlots: Set<Int>,
        installMode: InstallMode,
        onConfirm: (count: Int, remark: String?) -> Unit,
    ) {
        val dialogView = LayoutInflater.from(activity).inflate(R.layout.dialog_batch_clone, null)
        val ivIcon = dialogView.findViewById<ImageView>(R.id.ivDialogAppIcon)
        val tvName = dialogView.findViewById<TextView>(R.id.tvDialogAppName)
        val tvPkg = dialogView.findViewById<TextView>(R.id.tvDialogPackageName)
        val tvInstallMode = dialogView.findViewById<TextView>(R.id.tvDialogInstallMode)
        val etCount = dialogView.findViewById<EditText>(R.id.etCloneCount)
        val tvSlotPreview = dialogView.findViewById<TextView>(R.id.tvSlotPreview)
        val etRemark = dialogView.findViewById<EditText>(R.id.etCustomRemark)
        val tvTitlePreview = dialogView.findViewById<TextView>(R.id.tvTitlePreview)

        iconLoader.bind(ivIcon, primaryPackageName = item.packageName)
        tvName.text = item.displayName
        tvPkg.text = "${item.packageName} · v${item.versionName}"

        tvInstallMode.text = if (installMode == InstallMode.SHIZUKU_SILENT) {
            "当前安装模式：Shizuku 静默安装队列（全程自动完成，零确认弹窗）"
        } else {
            "当前安装模式：系统标准安装器回退模式（将按序逐个弹出系统确认安装）"
        }

        fun refreshPreviews() {
            val parsedCount = etCount.text?.toString()?.trim()?.toIntOrNull()
            if (parsedCount == null || parsedCount < 1) {
                tvSlotPreview.text = "请输入大于等于 1 的正整数"
                tvTitlePreview.text = ""
                return
            }
            val previewCount = parsedCount.coerceAtMost(MAX_SLOT_PREVIEW_ITEMS)
            val preview = CloneOrchestrator.allocateSlotsSkipping(occupiedSlots, previewCount)
            val suffix = if (parsedCount > preview.size) " 等共 $parsedCount 个" else ""
            val occupiedHint = if (occupiedSlots.isNotEmpty()) {
                "（已自动跳过占用槽位 ${occupiedSlots.sorted().joinToString("、") { "#$it" }}）"
            } else {
                ""
            }
            tvSlotPreview.text = "将分配分身槽位：${preview.joinToString("、") { "#$it" }}$suffix$occupiedHint"

            val remarkText = etRemark.text?.toString().orEmpty()
            val titleSamples = preview.take(MAX_TITLE_PREVIEW_ITEMS).map { slot ->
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

        val dialog = AlertDialog.Builder(activity)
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
                onConfirm(count, remark)
            }
        }
        dialog.setOnDismissListener {
            iconLoader.cancel(ivIcon)
        }
        dialog.show()
    }

    private const val MAX_SLOT_PREVIEW_ITEMS = 6
    private const val MAX_TITLE_PREVIEW_ITEMS = 3
}
