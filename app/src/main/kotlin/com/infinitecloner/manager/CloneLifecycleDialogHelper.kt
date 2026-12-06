package com.infinitecloner.manager

import android.app.Activity
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.infinitecloner.core.clone.CloneOrchestrator
import com.infinitecloner.core.clone.InstallMode
import com.infinitecloner.core.clone.InstalledCloneGroup
import com.infinitecloner.core.clone.InstalledCloneInfo

internal object CloneLifecycleDialogHelper {

    fun showEditRemarkDialog(
        activity: Activity,
        clone: InstalledCloneInfo,
        installMode: InstallMode,
        onConfirm: (newRemark: String?) -> Unit,
    ) {
        val view = LayoutInflater.from(activity).inflate(R.layout.dialog_edit_remark, null)
        val tvTarget = view.findViewById<TextView>(R.id.tvEditRemarkTarget)
        val etRemark = view.findViewById<EditText>(R.id.etEditRemark)
        val tvPreview = view.findViewById<TextView>(R.id.tvEditRemarkPreview)

        val modeHint = if (installMode == InstallMode.SHIZUKU_SILENT) {
            "Shizuku 静默覆盖"
        } else {
            "系统安装器覆盖"
        }
        tvTarget.text = "${clone.sourceDisplayName} · 分身槽位 #${clone.slotNumber}（$modeHint）"
        etRemark.setText(clone.remark.orEmpty())
        etRemark.setSelection(etRemark.text.length)

        fun updatePreview() {
            val raw = etRemark.text?.toString()
            val previewName = CloneOrchestrator.formatCloneDisplayName(
                sourceDisplayName = clone.sourceDisplayName,
                slotNumber = clone.slotNumber,
                batchCount = 1,
                sharedRemark = raw,
            )
            tvPreview.text = "覆盖后桌面标题预览：$previewName"
        }

        etRemark.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = updatePreview()
        })
        updatePreview()

        AlertDialog.Builder(activity)
            .setTitle(R.string.edit_remark_title)
            .setView(view)
            .setNegativeButton(R.string.batch_cancel_button, null)
            .setPositiveButton(R.string.confirm_save_remark) { _, _ ->
                val trimmed = etRemark.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                onConfirm(trimmed)
            }
            .show()
    }

    fun showResetDeviceConfirmDialog(
        activity: Activity,
        clone: InstalledCloneInfo,
        installMode: InstallMode,
        onConfirm: () -> Unit,
    ) {
        val clearNote = if (installMode == InstallMode.SHIZUKU_SILENT) {
            "当前 Shizuku 已激活，覆盖安装后将自动静默执行 pm clear 立即清空全部本地登录与缓存数据。"
        } else {
            "当前未启用 Shizuku，系统覆盖安装完成后，下次启动该分身首帧将自动自清空全部旧本地数据并启用新设备档案。"
        }
        val message = buildString {
            append("确定对「").append(clone.displayName).append("」（分身槽位 #").append(clone.slotNumber).append("）执行一键换机重置？\n\n")
            append("• 该分身的本地账号登录态与缓存数据将被彻底清空。\n")
            append("• 将为其轮换一套全新的虚拟设备档案（全新 ANDROID_ID 与 OAID），对服务端表现为一台从未登录过的新手机。\n")
            append("• 当前摘要：").append(clone.profileDigest).append("\n")
            append("• 同组其余分身实例与正版源应用不受任何影响。\n\n")
            append(clearNote)
        }
        AlertDialog.Builder(activity)
            .setTitle("确认一键换机重置")
            .setMessage(message)
            .setNegativeButton(R.string.batch_cancel_button, null)
            .setPositiveButton("确认换机重置") { _, _ -> onConfirm() }
            .show()
    }

    fun showOverlayUpgradeConfirmDialog(
        activity: Activity,
        group: InstalledCloneGroup,
        installMode: InstallMode,
        onConfirm: () -> Unit,
    ) {
        val modeNote = if (installMode == InstallMode.SHIZUKU_SILENT) {
            "Shizuku 静默队列覆盖升级（全程零弹窗）"
        } else {
            "系统安装器逐个覆盖确认"
        }
        val permSummary = group.clones
            .flatMap { it.addedPermissions }
            .distinct()
            .take(4)
            .joinToString("、") { it.substringAfterLast('.') }
        val permLine = if (permSummary.isNotEmpty()) {
            "• 新增镜像声明：$permSummary 等\n"
        } else {
            ""
        }
        val message = buildString {
            append("将为「").append(group.sourceDisplayName).append("」名下的全部 ")
            append(group.clones.size).append(" 个分身实例执行免卸载无损覆盖升级：\n\n")
            append("• 同步源应用版本：v").append(group.sourceVersionName ?: "最新").append("\n")
            append(permLine)
            append("• 完整保留每个分身的本地登录数据、自定义备注与原有虚拟设备档案。\n")
            append("• 执行模式：").append(modeNote)
        }
        AlertDialog.Builder(activity)
            .setTitle("一键无损覆盖升级")
            .setMessage(message)
            .setNegativeButton(R.string.batch_cancel_button, null)
            .setPositiveButton("开始无损升级") { _, _ -> onConfirm() }
            .show()
    }

    fun showUninstallSingleConfirmDialog(
        activity: Activity,
        clone: InstalledCloneInfo,
        installMode: InstallMode,
        onConfirm: () -> Unit,
    ) {
        val modeNote = if (installMode == InstallMode.SHIZUKU_SILENT) {
            "将通过 Shizuku 静默卸载该分身实例。"
        } else {
            "将调起系统卸载确认窗口卸载该分身实例。"
        }
        AlertDialog.Builder(activity)
            .setTitle("卸载分身实例")
            .setMessage(
                "确定卸载「${clone.displayName}」（分身槽位 #${clone.slotNumber}）？\n\n" +
                    "卸载后该分身的本地登录数据将被清除；正版源应用与其余分身实例不受影响。\n$modeNote",
            )
            .setNegativeButton(R.string.batch_cancel_button, null)
            .setPositiveButton("确认卸载") { _, _ -> onConfirm() }
            .show()
    }

    fun showUninstallGroupConfirmDialog(
        activity: Activity,
        group: InstalledCloneGroup,
        installMode: InstallMode,
        onConfirm: () -> Unit,
    ) {
        val slotsText = group.clones.joinToString("、") { "#${it.slotNumber}" }
        val modeNote = if (installMode == InstallMode.SHIZUKU_SILENT) {
            "Shizuku 静默批量卸载（全程零弹窗）"
        } else {
            "系统卸载器按序逐个确认"
        }
        AlertDialog.Builder(activity)
            .setTitle("整组批量卸载分身")
            .setMessage(
                "确定批量卸载「${group.sourceDisplayName}」名下的全部 ${group.clones.size} 个分身实例（槽位 $slotsText）？\n\n" +
                    "• 仅卸载分身实例，官方正版源应用将完好保留。\n" +
                    "• 执行模式：$modeNote",
            )
            .setNegativeButton(R.string.batch_cancel_button, null)
            .setPositiveButton("确认整组卸载") { _, _ -> onConfirm() }
            .show()
    }
}
