package com.infinitecloner.stub

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.infinitecloner.core.runtime.StubRuntime

class RecoveryGuideActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val title = intent.getStringExtra(EXTRA_TITLE) ?: "正版源应用未安装"
        val message = intent.getStringExtra(EXTRA_MESSAGE)
            ?: "请先重新安装对应的官方正版源应用，本分身实例的本地数据已完整保留。"

        val root = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#F7F9FC"))
            isFillViewport = true
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val pad = dp(24)
            setPadding(pad, dp(56), pad, dp(32))
        }

        val badgeView = TextView(this).apply {
            text = "InfiniteCloner 恢复引导"
            textSize = 13f
            setTextColor(Color.parseColor("#1D4ED8"))
            typeface = Typeface.DEFAULT_BOLD
        }
        container.addView(badgeView)

        val titleView = TextView(this).apply {
            text = title
            textSize = 22f
            setTextColor(Color.parseColor("#111827"))
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(16))
        }
        container.addView(titleView)

        val messageView = TextView(this).apply {
            text = message
            textSize = 15f
            setTextColor(Color.parseColor("#374151"))
            setLineSpacing(dp(4).toFloat(), 1.0f)
            setBackgroundColor(Color.WHITE)
            val cardPad = dp(18)
            setPadding(cardPad, cardPad, cardPad, cardPad)
        }
        container.addView(
            messageView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        val retryButton = Button(this).apply {
            text = "重新检测并启动"
            setOnClickListener {
                val restartIntent = packageManager.getLaunchIntentForPackage(packageName)
                if (restartIntent != null) {
                    restartIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    startActivity(restartIntent)
                }
                finish()
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }
        container.addView(
            retryButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(24) },
        )

        val latestCrash = StubRuntime.readLatestCrashSummary(filesDir)
        if (!latestCrash.isNullOrBlank()) {
            val copyLogButton = Button(this).apply {
                text = "复制脱敏崩溃诊断摘要"
                setOnClickListener {
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("InfiniteCloner Crash Summary", latestCrash))
                    Toast.makeText(this@RecoveryGuideActivity, "已复制脱敏诊断摘要", Toast.LENGTH_SHORT).show()
                }
            }
            container.addView(
                copyLogButton,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(12) },
            )
        }

        root.addView(container)
        setContentView(root)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_MESSAGE = "extra_message"
    }
}
