package com.infinitecloner.stub

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.infinitecloner.core.runtime.BootstrapDecision

class StubLauncherActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        when (val decision = StubRuntimeSession.decision) {
            is BootstrapDecision.LaunchSourceApp -> {
                val launcherClass = decision.sourceInfo.launcherActivityName
                if (launcherClass.isNullOrBlank()) {
                    openRecoveryGuide(
                        title = "无法定位源应用启动入口",
                        message = "源应用「${decision.seed.sourceDisplayName}」未声明可启动的主界面 Activity。",
                    )
                } else {
                    val targetIntent = Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_LAUNCHER)
                        setClassName(packageName, launcherClass)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    }
                    startActivity(CloneIntentRewriter.wrapIfNeeded(targetIntent))
                }
            }

            is BootstrapDecision.ShowRecoveryGuide -> {
                openRecoveryGuide(
                    title = decision.title,
                    message = decision.message,
                )
            }

            is BootstrapDecision.ShowStartupError -> {
                openRecoveryGuide(
                    title = decision.title,
                    message = "启动分身实例时捕获到异常，已将脱敏诊断摘要写入分身私有存储。\n\n${decision.sanitizedSummary.take(800)}",
                )
            }

            null -> {
                openRecoveryGuide(
                    title = "分身实例未完成初始化",
                    message = "请重新打开本分身实例或通过分身管理器重新生成。",
                )
            }
        }
        finish()
    }

    private fun openRecoveryGuide(title: String, message: String) {
        val clonePkg = StubRuntimeSession.clonePackageName.ifEmpty { packageName }
        val intent = Intent().apply {
            setClassName(clonePkg, RecoveryGuideActivity::class.java.name)
            putExtra(RecoveryGuideActivity.EXTRA_TITLE, title)
            putExtra(RecoveryGuideActivity.EXTRA_MESSAGE, message)
        }
        startActivity(intent)
    }
}

open class StubProxyActivity : Activity()
open class StubProxyActivitySingleTop : StubProxyActivity()
class StubProxyActivitySingleTop1 : StubProxyActivitySingleTop()
class StubProxyActivitySingleTop2 : StubProxyActivitySingleTop()
class StubProxyActivitySingleTop3 : StubProxyActivitySingleTop()
class StubProxyActivitySingleTop4 : StubProxyActivitySingleTop()
class StubProxyActivitySingleTop5 : StubProxyActivitySingleTop()
class StubProxyActivitySingleTop6 : StubProxyActivitySingleTop()
class StubProxyActivitySingleTop7 : StubProxyActivitySingleTop()

open class StubProxyActivitySingleTask : StubProxyActivity()
class StubProxyActivitySingleTask1 : StubProxyActivitySingleTask()
class StubProxyActivitySingleTask2 : StubProxyActivitySingleTask()
class StubProxyActivitySingleTask3 : StubProxyActivitySingleTask()
class StubProxyActivitySingleTask4 : StubProxyActivitySingleTask()
class StubProxyActivitySingleTask5 : StubProxyActivitySingleTask()
class StubProxyActivitySingleTask6 : StubProxyActivitySingleTask()
class StubProxyActivitySingleTask7 : StubProxyActivitySingleTask()

open class StubProxyActivitySingleInstance : StubProxyActivity()
class StubProxyActivitySingleInstance1 : StubProxyActivitySingleInstance()
class StubProxyActivitySingleInstance2 : StubProxyActivitySingleInstance()
class StubProxyActivitySingleInstance3 : StubProxyActivitySingleInstance()
