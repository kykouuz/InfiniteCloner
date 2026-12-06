package com.infinitecloner.stub

import android.app.Application
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Resources
import android.os.Build
import android.os.Handler
import android.util.Log
import com.infinitecloner.core.runtime.BootstrapDecision
import com.infinitecloner.core.runtime.SourceAppRuntimeInfo
import com.infinitecloner.core.runtime.StubRuntime
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.File

class StubApplication : Application() {
    private var sourceApplication: Application? = null
    private var attachedBaseContext: Context? = null

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        attachedBaseContext = base
        StubRuntimeSession.clonePackageName = base.packageName

        installGlobalCrashHandler(base)

        val seedJson = runCatching {
            base.assets.open(CLONE_SEED_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull()

        val decision = try {
            StubRuntime.bootstrap(
                seedJson = seedJson,
                privateStorageDir = base.filesDir,
                sourceAppProbe = { targetPkg -> probeSourceApp(base, targetPkg) },
            )
        } catch (t: Throwable) {
            recordStartupFailure(
                storageDir = base.filesDir,
                clonePackage = base.packageName,
                targetPackage = StubRuntimeSession.targetPackageName,
                title = "分身启动初始化异常",
                throwable = t,
            )
        }

        StubRuntimeSession.decision = decision

        if (decision is BootstrapDecision.LaunchSourceApp) {
            StubRuntimeSession.targetPackageName = decision.seed.targetPackageName
            try {
                prepareSourceRuntimeEnvironment(base, decision.sourceInfo)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed preparing dynamic source runtime", t)
                StubRuntimeSession.decision = recordStartupFailure(
                    storageDir = base.filesDir,
                    clonePackage = base.packageName,
                    targetPackage = decision.seed.targetPackageName,
                    title = "源应用动态加载失败",
                    throwable = t,
                )
            }
        } else if (decision is BootstrapDecision.ShowRecoveryGuide) {
            StubRuntimeSession.targetPackageName = decision.targetPackageName
        }
    }

    override fun onCreate() {
        super.onCreate()
        val decision = StubRuntimeSession.decision
        if (decision !is BootstrapDecision.LaunchSourceApp) return

        val appClassName = decision.sourceInfo.applicationClassName
        if (!appClassName.isNullOrBlank()) {
            try {
                bootstrapSourceApplication(appClassName)
            } catch (t: Throwable) {
                Log.e(TAG, "Source Application.onCreate failed", t)
                StubRuntimeSession.decision = recordStartupFailure(
                    storageDir = filesDir,
                    clonePackage = packageName,
                    targetPackage = decision.seed.targetPackageName,
                    title = "源应用初始化异常",
                    throwable = t,
                )
            }
        }
    }

    private fun recordStartupFailure(
        storageDir: File,
        clonePackage: String,
        targetPackage: String?,
        title: String,
        throwable: Throwable,
    ): BootstrapDecision.ShowStartupError {
        val crash = StubRuntime.recordCrash(
            privateStorageDir = storageDir,
            threadName = Thread.currentThread().name,
            throwable = throwable,
            clonePackageName = clonePackage,
            targetPackageName = targetPackage,
        )
        return BootstrapDecision.ShowStartupError(
            title = title,
            sanitizedSummary = crash.sanitizedSummary,
            crashLogFile = crash.logFile,
        )
    }

    private fun installGlobalCrashHandler(base: Context) {
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                StubRuntime.recordCrash(
                    privateStorageDir = base.filesDir,
                    threadName = thread.name,
                    throwable = throwable,
                    clonePackageName = base.packageName,
                    targetPackageName = StubRuntimeSession.targetPackageName,
                )
            }
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    @Suppress("DEPRECATION")
    private fun probeSourceApp(base: Context, targetPackageName: String): SourceAppRuntimeInfo? {
        val pm = base.packageManager
        val pkgInfo = try {
            val flags = PackageManager.GET_ACTIVITIES or PackageManager.GET_META_DATA
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(targetPackageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                pm.getPackageInfo(targetPackageName, flags)
            }
        } catch (_: PackageManager.NameNotFoundException) {
            return null
        }

        val appInfo = pkgInfo.applicationInfo ?: return null
        val activitiesMap = linkedMapOf<String, ActivityInfo>()
        pkgInfo.activities?.forEach { info ->
            activitiesMap[info.name] = info
        }
        StubRuntimeSession.sourceActivities = activitiesMap
        StubRuntimeSession.sourceApplicationTheme = appInfo.theme

        val launchIntent = pm.getLaunchIntentForPackage(targetPackageName)
        val resolvedLaunchActivity = launchIntent?.let { intent ->
            val resolvedInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(0L))?.activityInfo
            } else {
                pm.resolveActivity(intent, 0)?.activityInfo
            }
            resolvedInfo?.targetActivity ?: resolvedInfo?.name ?: intent.component?.className
        } ?: pkgInfo.activities?.firstOrNull()?.let { it.targetActivity ?: it.name }

        return SourceAppRuntimeInfo(
            packageName = targetPackageName,
            versionCode = pkgInfo.longVersionCode,
            baseApkPath = appInfo.sourceDir,
            splitApkPaths = appInfo.splitSourceDirs?.toList().orEmpty(),
            nativeLibraryDir = appInfo.nativeLibraryDir,
            applicationClassName = appInfo.className,
            launcherActivityName = resolvedLaunchActivity,
            applicationThemeResId = appInfo.theme,
        )
    }

    private fun prepareSourceRuntimeEnvironment(base: Context, sourceInfo: SourceAppRuntimeInfo) {
        HiddenApiBypass.addHiddenApiExemptions("")

        val apkList = buildList {
            add(sourceInfo.baseApkPath)
            addAll(sourceInfo.splitApkPaths)
        }
        val allApkPaths = apkList.joinToString(File.pathSeparator)
        val librarySearchPaths = buildList {
            sourceInfo.nativeLibraryDir?.takeIf { it.isNotBlank() }?.let { add(it) }
            apkList.forEach { apkPath -> add("$apkPath!/lib/arm64-v8a") }
        }.joinToString(File.pathSeparator)

        val stubClassLoader = base.classLoader
        val bootClassLoader = ClassLoader.getSystemClassLoader().parent ?: stubClassLoader.parent!!
        val cloneClassLoader = CloneClassLoader(
            sourceDexPath = allApkPaths,
            sourceLibrarySearchPath = librarySearchPaths,
            stubClassLoader = stubClassLoader,
            bootClassLoader = bootClassLoader,
        )
        StubRuntimeSession.cloneClassLoader = cloneClassLoader
        Thread.currentThread().contextClassLoader = cloneClassLoader

        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val currentActivityThread = AndroidReflection.findMethod(activityThreadClass, "currentActivityThread")!!
            .invoke(null)!!

        val loadedApk = AndroidReflection.getFieldValue(base, "mPackageInfo")
            ?: error("ContextImpl.mPackageInfo not found")

        // Patch LoadedApk ClassLoader
        AndroidReflection.setFieldValue(loadedApk, "mClassLoader", cloneClassLoader)
        AndroidReflection.setFieldValue(loadedApk, "mDefaultClassLoader", cloneClassLoader)

        // Patch LoadedApk ApplicationInfo paths (preserve clone packageName, uid, and isolated dataDir!)
        val loadedAppInfo = AndroidReflection.getFieldValue(loadedApk, "mApplicationInfo") as ApplicationInfo
        loadedAppInfo.sourceDir = sourceInfo.baseApkPath
        loadedAppInfo.publicSourceDir = sourceInfo.baseApkPath
        loadedAppInfo.splitSourceDirs = sourceInfo.splitApkPaths.toTypedArray().takeIf { it.isNotEmpty() }
        loadedAppInfo.splitPublicSourceDirs = loadedAppInfo.splitSourceDirs
        if (!sourceInfo.nativeLibraryDir.isNullOrBlank()) {
            loadedAppInfo.nativeLibraryDir = sourceInfo.nativeLibraryDir
        }
        if (sourceInfo.applicationThemeResId != 0) {
            loadedAppInfo.theme = sourceInfo.applicationThemeResId
        }
        runCatching {
            val sourceAppInfo = base.packageManager.getApplicationInfo(
                sourceInfo.packageName,
                PackageManager.GET_META_DATA,
            )
            loadedAppInfo.metaData = sourceAppInfo.metaData
        }
        StubRuntimeSession.stubApplicationInfo = loadedAppInfo

        // Patch LoadedApk Resources to point to unmodified source APK (+ splits)
        AndroidReflection.setFieldValue(loadedApk, "mResDir", sourceInfo.baseApkPath)
        AndroidReflection.setFieldValue(loadedApk, "mSplitResDirs", loadedAppInfo.splitSourceDirs)
        AndroidReflection.setFieldValue(loadedApk, "mResources", null)

        val getResourcesMethod = AndroidReflection.findMethod(loadedApk.javaClass, "getResources")
            ?: AndroidReflection.findMethod(loadedApk.javaClass, "getResources", activityThreadClass)
            ?: error("LoadedApk.getResources method not found")
        val sourceResources = if (getResourcesMethod.parameterCount == 0) {
            getResourcesMethod.invoke(loadedApk) as Resources
        } else {
            getResourcesMethod.invoke(loadedApk, currentActivityThread) as Resources
        }

        AndroidReflection.setFieldValue(base, "mResources", sourceResources)
        AndroidReflection.setFieldValue(base, "mTheme", null)

        // Hook Instrumentation
        val baseInstrumentation = AndroidReflection.getFieldValue(currentActivityThread, "mInstrumentation")
            as android.app.Instrumentation
        AndroidReflection.setFieldValue(
            currentActivityThread,
            "mInstrumentation",
            CloneInstrumentation(baseInstrumentation),
        )

        // Hook ActivityThread.mH callback to unwrap proxy activities in LaunchActivityItem
        val mH = AndroidReflection.getFieldValue(currentActivityThread, "mH") as Handler
        val existingCallback = AndroidReflection.getFieldValue(mH, "mCallback") as? Handler.Callback
        AndroidReflection.setFieldValue(mH, "mCallback", CloneTransactionCallback(existingCallback))
    }

    @Suppress("UNCHECKED_CAST")
    private fun bootstrapSourceApplication(appClassName: String) {
        val base = attachedBaseContext ?: return
        val cl = StubRuntimeSession.cloneClassLoader ?: classLoader
        val realApp = cl.loadClass(appClassName).getDeclaredConstructor().newInstance() as Application

        val attachMethod = AndroidReflection.findMethod(Application::class.java, "attach", Context::class.java)
            ?: error("Application.attach(Context) not found")
        attachMethod.invoke(realApp, base)

        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val currentActivityThread = AndroidReflection.findMethod(activityThreadClass, "currentActivityThread")!!
            .invoke(null)!!
        val loadedApk = AndroidReflection.getFieldValue(base, "mPackageInfo")

        AndroidReflection.setFieldValue(loadedApk, "mApplication", realApp)
        AndroidReflection.setFieldValue(currentActivityThread, "mInitialApplication", realApp)
        AndroidReflection.findMethod(base.javaClass, "setOuterContext", Context::class.java)
            ?.invoke(base, realApp)

        val allApps = AndroidReflection.getFieldValue(currentActivityThread, "mAllApplications") as? MutableList<Application>
        if (allApps != null) {
            allApps.remove(this)
            if (realApp !in allApps) allApps.add(realApp)
        }

        sourceApplication = realApp
        realApp.onCreate()
    }

    companion object {
        private const val TAG = "StubApplication"
        private const val CLONE_SEED_ASSET = "ic_clone_seed.json"
    }
}
