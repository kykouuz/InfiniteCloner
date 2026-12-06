package com.infinitecloner.stub

import android.app.Activity
import android.app.Instrumentation
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Message
import android.util.Log

internal object CloneIntentRewriter {
    const val EXTRA_TARGET_INTENT = "com.infinitecloner.stub.EXTRA_TARGET_INTENT"

    private val SINGLE_TOP_POOL = listOf(
        StubProxyActivitySingleTop::class.java.name,
        StubProxyActivitySingleTop1::class.java.name,
        StubProxyActivitySingleTop2::class.java.name,
        StubProxyActivitySingleTop3::class.java.name,
        StubProxyActivitySingleTop4::class.java.name,
        StubProxyActivitySingleTop5::class.java.name,
        StubProxyActivitySingleTop6::class.java.name,
        StubProxyActivitySingleTop7::class.java.name,
    )

    private val SINGLE_TASK_POOL = listOf(
        StubProxyActivitySingleTask::class.java.name,
        StubProxyActivitySingleTask1::class.java.name,
        StubProxyActivitySingleTask2::class.java.name,
        StubProxyActivitySingleTask3::class.java.name,
        StubProxyActivitySingleTask4::class.java.name,
        StubProxyActivitySingleTask5::class.java.name,
        StubProxyActivitySingleTask6::class.java.name,
        StubProxyActivitySingleTask7::class.java.name,
    )

    private val SINGLE_INSTANCE_POOL = listOf(
        StubProxyActivitySingleInstance::class.java.name,
        StubProxyActivitySingleInstance1::class.java.name,
        StubProxyActivitySingleInstance2::class.java.name,
        StubProxyActivitySingleInstance3::class.java.name,
    )

    private val STUB_MANIFEST_ACTIVITIES: Set<String> = buildSet {
        add(StubLauncherActivity::class.java.name)
        add(RecoveryGuideActivity::class.java.name)
        add(StubProxyActivity::class.java.name)
        add(StubProxyActivityTranslucent::class.java.name)
        addAll(SINGLE_TOP_POOL)
        addAll(SINGLE_TASK_POOL)
        addAll(SINGLE_INSTANCE_POOL)
    }

    private val assignedSingleTop = LinkedHashMap<String, String>()
    private val assignedSingleTask = LinkedHashMap<String, String>()
    private val assignedSingleInstance = LinkedHashMap<String, String>()

    fun wrapIfNeeded(intent: Intent): Intent {
        if (intent.hasExtra(EXTRA_TARGET_INTENT)) return intent
        val clonePkg = StubRuntimeSession.clonePackageName
        val targetPkg = StubRuntimeSession.targetPackageName ?: return intent
        val component = intent.component ?: return intent

        val isSourceOrClonePkg = component.packageName == targetPkg || component.packageName == clonePkg
        if (!isSourceOrClonePkg) return intent
        if (component.className in STUB_MANIFEST_ACTIVITIES) return intent

        val rawTargetClassName = resolveFullClassName(targetPkg, component.className)
        val rawInfo = StubRuntimeSession.sourceActivities[rawTargetClassName]
        val resolvedClassName = rawInfo?.targetActivity?.let { resolveFullClassName(targetPkg, it) }
            ?: rawTargetClassName
        val activityInfo = StubRuntimeSession.sourceActivities[resolvedClassName] ?: rawInfo
        val proxyClassName = selectProxyActivityClass(resolvedClassName, activityInfo)

        val cleanTarget = Intent(intent).apply {
            setComponent(ComponentName(targetPkg, resolvedClassName))
        }
        return Intent().apply {
            setClassName(clonePkg, proxyClassName)
            setFlags(intent.flags)
            putExtra(EXTRA_TARGET_INTENT, cleanTarget)
        }
    }

    fun unwrapTargetIntent(proxyIntent: Intent?): Intent? =
        unwrapParcelableIntent(proxyIntent, EXTRA_TARGET_INTENT)

    @Suppress("DEPRECATION")
    internal fun unwrapParcelableIntent(proxyIntent: Intent?, extraKey: String): Intent? {
        if (proxyIntent == null) return null
        proxyIntent.setExtrasClassLoader(StubRuntimeSession.activeClassLoader() ?: javaClass.classLoader)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            proxyIntent.getParcelableExtra(extraKey, Intent::class.java)
        } else {
            proxyIntent.getParcelableExtra(extraKey)
        }
    }

    fun buildPatchedActivityInfo(targetClassName: String): ActivityInfo? {
        val stubAppInfo = StubRuntimeSession.stubApplicationInfo ?: return null
        val targetPkg = StubRuntimeSession.targetPackageName ?: StubRuntimeSession.clonePackageName
        val sourceInfo = StubRuntimeSession.sourceActivities[targetClassName]
        return if (sourceInfo != null) {
            ActivityInfo(sourceInfo).apply {
                packageName = targetPkg
                applicationInfo = stubAppInfo
                if (theme == 0) {
                    theme = StubRuntimeSession.sourceApplicationTheme
                }
            }
        } else {
            // Hot-update fallback: source app added a new Activity not present in initial cache
            ActivityInfo().apply {
                name = targetClassName
                packageName = targetPkg
                applicationInfo = stubAppInfo
                theme = StubRuntimeSession.sourceApplicationTheme
                exported = false
                enabled = true
            }
        }
    }

    internal fun resolveFullClassName(pkg: String, rawClassName: String): String {
        return when {
            rawClassName.startsWith(".") -> "$pkg$rawClassName"
            '.' !in rawClassName -> "$pkg.$rawClassName"
            else -> rawClassName
        }
    }

    @Synchronized
    private fun selectProxyActivityClass(targetClassName: String, info: ActivityInfo?): String {
        val launchMode = info?.launchMode ?: ActivityInfo.LAUNCH_MULTIPLE
        return when (launchMode) {
            ActivityInfo.LAUNCH_SINGLE_TOP -> allocatePoolSlot(targetClassName, assignedSingleTop, SINGLE_TOP_POOL)
            ActivityInfo.LAUNCH_SINGLE_TASK -> allocatePoolSlot(targetClassName, assignedSingleTask, SINGLE_TASK_POOL)
            ActivityInfo.LAUNCH_SINGLE_INSTANCE -> allocatePoolSlot(targetClassName, assignedSingleInstance, SINGLE_INSTANCE_POOL)
            else -> StubProxyActivity::class.java.name
        }
    }

    private fun allocatePoolSlot(
        targetClassName: String,
        table: LinkedHashMap<String, String>,
        pool: List<String>,
    ): String {
        table[targetClassName]?.let { return it }
        val slot = pool[table.size % pool.size]
        table[targetClassName] = slot
        return slot
    }
}

internal class CloneInstrumentation(
    private val base: Instrumentation,
) : Instrumentation() {

    @Suppress("unused")
    fun execStartActivity(
        who: Context,
        contextThread: IBinder,
        token: IBinder?,
        target: Activity?,
        intent: Intent,
        requestCode: Int,
        options: Bundle?,
    ): ActivityResult? = invokeBaseExecStartActivity(
        who = who,
        contextThread = contextThread,
        token = token,
        targetType = Activity::class.java,
        target = target,
        intent = intent,
        requestCode = requestCode,
        options = options,
    )

    @Suppress("unused")
    fun execStartActivity(
        who: Context,
        contextThread: IBinder,
        token: IBinder?,
        target: String?,
        intent: Intent,
        requestCode: Int,
        options: Bundle?,
    ): ActivityResult? = invokeBaseExecStartActivity(
        who = who,
        contextThread = contextThread,
        token = token,
        targetType = String::class.java,
        target = target,
        intent = intent,
        requestCode = requestCode,
        options = options,
    )

    private fun invokeBaseExecStartActivity(
        who: Context,
        contextThread: IBinder,
        token: IBinder?,
        targetType: Class<*>,
        target: Any?,
        intent: Intent,
        requestCode: Int,
        options: Bundle?,
    ): ActivityResult? {
        val rewritten = StubProxyProvider.rewriteOutgoingIntentUris(
            CloneIntentRewriter.wrapIfNeeded(intent),
        )
        val method = AndroidReflection.findMethod(
            base.javaClass,
            "execStartActivity",
            Context::class.java,
            IBinder::class.java,
            IBinder::class.java,
            targetType,
            Intent::class.java,
            Int::class.javaPrimitiveType!!,
            Bundle::class.java,
        ) ?: error("Instrumentation.execStartActivity(${targetType.simpleName}) not found")
        return method.invoke(base, who, contextThread, token, target, rewritten, requestCode, options) as? ActivityResult
    }

    override fun newActivity(cl: ClassLoader, className: String, intent: Intent): Activity {
        val unwrapped = CloneIntentRewriter.unwrapTargetIntent(intent)
        val realClassName = unwrapped?.component?.className ?: className

        if (realClassName.startsWith("com.infinitecloner.stub.")) {
            val stubCl = StubRuntimeSession.stubClassLoader ?: javaClass.classLoader!!
            return stubCl.loadClass(realClassName).getDeclaredConstructor().newInstance() as Activity
        }

        val effectiveCl = StubRuntimeSession.activeClassLoader() ?: cl

        val sourceFactory = StubRuntimeSession.sourceAppComponentFactory
        if (sourceFactory != null) {
            val fromFactory = runCatching {
                sourceFactory.instantiateActivity(effectiveCl, realClassName, unwrapped ?: intent)
            }.getOrNull()
            if (fromFactory != null) return fromFactory
        }

        return try {
            effectiveCl.loadClass(realClassName).getDeclaredConstructor().newInstance() as Activity
        } catch (t: Throwable) {
            Log.e(TAG, "Failed instantiating activity $realClassName, falling back to base", t)
            base.newActivity(effectiveCl, realClassName, unwrapped ?: intent)
        }
    }

    override fun callActivityOnCreate(activity: Activity, icicle: Bundle?) {
        StubRuntimeSession.identityContext?.let { identity ->
            DualFaceBinderHooks.fixContextIdentity(activity.baseContext, identity)
        }
        base.callActivityOnCreate(activity, icicle)
    }

    override fun callActivityOnNewIntent(activity: Activity, intent: Intent?) {
        val unwrapped = CloneIntentRewriter.unwrapTargetIntent(intent) ?: intent
        base.callActivityOnNewIntent(activity, unwrapped)
    }

    companion object {
        private const val TAG = "CloneInstrumentation"
    }
}

internal class CloneTransactionCallback(
    private val originalCallback: Handler.Callback?,
) : Handler.Callback {

    override fun handleMessage(msg: Message): Boolean {
        if (msg.what == EXECUTE_TRANSACTION && msg.obj != null) {
            runCatching { patchClientTransaction(msg.obj) }
                .onFailure { Log.e(TAG, "Failed patching ClientTransaction", it) }
        }
        return originalCallback?.handleMessage(msg) ?: false
    }

    private fun patchClientTransaction(transaction: Any) {
        val items = collectTransactionItems(transaction)
        for (item in items) {
            when (item.javaClass.name) {
                LAUNCH_ACTIVITY_ITEM -> patchLaunchActivityItem(item)
                NEW_INTENT_ITEM -> patchNewIntentItem(item)
            }
        }
    }

    private fun collectTransactionItems(transaction: Any): List<Any> {
        val result = mutableListOf<Any>()
        // Android 14/15: mTransactionItems
        (AndroidReflection.getFieldValue(transaction, "mTransactionItems") as? List<*>)?.forEach {
            if (it != null) result += it
        }
        // Android 9-13 fallback: mActivityCallbacks
        (AndroidReflection.getFieldValue(transaction, "mActivityCallbacks") as? List<*>)?.forEach {
            if (it != null) result += it
        }
        return result
    }

    private fun patchLaunchActivityItem(item: Any) {
        val rawIntent = AndroidReflection.getFieldValue(item, "mIntent") as? Intent ?: return
        val targetIntent = CloneIntentRewriter.unwrapTargetIntent(rawIntent) ?: return
        val targetClassName = targetIntent.component?.className ?: return

        AndroidReflection.setFieldValue(item, "mIntent", targetIntent)
        val patchedInfo = CloneIntentRewriter.buildPatchedActivityInfo(targetClassName)
        if (patchedInfo != null) {
            AndroidReflection.setFieldValue(item, "mInfo", patchedInfo)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun patchNewIntentItem(item: Any) {
        val intents = AndroidReflection.getFieldValue(item, "mIntents") as? MutableList<Any> ?: return
        for (i in intents.indices) {
            val referrerIntent = intents[i] as? Intent ?: continue
            val targetIntent = CloneIntentRewriter.unwrapTargetIntent(referrerIntent) ?: continue
            referrerIntent.component = targetIntent.component
            referrerIntent.action = targetIntent.action
            referrerIntent.data = targetIntent.data
            referrerIntent.replaceExtras(targetIntent.extras)
        }
    }

    companion object {
        private const val TAG = "CloneTxCallback"
        private const val EXECUTE_TRANSACTION = 159
        private const val LAUNCH_ACTIVITY_ITEM = "android.app.servertransaction.LaunchActivityItem"
        private const val NEW_INTENT_ITEM = "android.app.servertransaction.NewIntentItem"
    }
}
