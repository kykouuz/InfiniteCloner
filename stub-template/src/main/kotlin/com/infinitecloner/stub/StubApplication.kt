package com.infinitecloner.stub

import android.annotation.SuppressLint
import android.app.AppComponentFactory
import android.app.Application
import android.content.ContentProvider
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.content.res.Resources
import android.os.Build
import android.os.Handler
import android.os.Process
import android.util.Log
import com.infinitecloner.core.runtime.BootstrapDecision
import com.infinitecloner.core.runtime.CloneIdentityContext
import com.infinitecloner.core.runtime.CloneStoragePolicyContext
import com.infinitecloner.core.runtime.SourceAppRuntimeInfo
import com.infinitecloner.core.runtime.StubRuntime
import com.infinitecloner.core.runtime.VirtualDeviceProfile
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.File
import java.lang.ref.WeakReference

class StubApplication : Application() {
    private var attachedBaseContext: Context? = null
    private var genuineSourcePackageInfo: PackageInfo? = null

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        attachedBaseContext = base
        StubRuntimeSession.clonePackageName = base.packageName

        if (isDiagnosticsProcess()) {
            return
        }

        installGlobalCrashHandler(base)

        val seedJson = runCatching {
            base.assets.open(CLONE_SEED_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull()

        val decision = try {
            StubRuntime.bootstrap(
                seedJson = seedJson,
                privateStorageDir = base.filesDir,
                sourceAppProbe = { targetPkg -> probeSourceApp(base, targetPkg) },
                additionalDataDirsToWipe = collectCloneDataDirsForReset(base),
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
            StubRuntimeSession.virtualDeviceProfile = decision.virtualDeviceProfile
            try {
                prepareSourceRuntimeEnvironment(base, decision.sourceInfo, decision.virtualDeviceProfile)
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
        if (isDiagnosticsProcess()) return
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
                    clonePackage = StubRuntimeSession.clonePackageName,
                    targetPackage = decision.seed.targetPackageName,
                    title = "源应用初始化异常",
                    throwable = t,
                )
            }
        }
    }

    private fun collectCloneDataDirsForReset(base: Context): List<File> {
        val dirs = linkedSetOf<File>()
        val filesCanonical = runCatching { base.filesDir.canonicalPath }.getOrNull()

        fun addDataDirChildren(root: File?) {
            if (root == null || !root.isDirectory) return
            root.listFiles()?.forEach { child ->
                if (!child.isDirectory || child.name == "lib") return@forEach
                val childCanonical = runCatching { child.canonicalPath }.getOrNull()
                if (childCanonical != null && childCanonical == filesCanonical) return@forEach
                dirs += child
            }
        }

        // Internal credential-encrypted storage (/data/user/<uid>/<clonePkg>/*)
        addDataDirChildren(base.dataDir)

        // Internal device-protected storage (/data/user_de/<uid>/<clonePkg>/*)
        runCatching { base.createDeviceProtectedStorageContext().dataDir }
            .getOrNull()
            ?.let { deDataDir -> addDataDirChildren(deDataDir) }

        // External app-specific storage (/Android/data, /Android/obb, /Android/media)
        runCatching { base.getExternalFilesDir(null)?.parentFile }.getOrNull()?.let { dirs += it }
        runCatching { base.obbDir }.getOrNull()?.let { dirs += it }
        @Suppress("DEPRECATION")
        runCatching { base.externalMediaDirs }.getOrNull()?.forEach { mediaDir ->
            if (mediaDir != null) dirs += mediaDir
        }
        return dirs.toList()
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
                    clonePackageName = StubRuntimeSession.clonePackageName,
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
            val flags = PackageManager.GET_ACTIVITIES or
                PackageManager.GET_SERVICES or
                PackageManager.GET_PROVIDERS or
                PackageManager.GET_META_DATA or
                PackageManager.GET_SIGNATURES or
                PackageManager.GET_SIGNING_CERTIFICATES
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(targetPackageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                pm.getPackageInfo(targetPackageName, flags)
            }
        } catch (_: PackageManager.NameNotFoundException) {
            return null
        }

        val appInfo = pkgInfo.applicationInfo ?: return null
        genuineSourcePackageInfo = pkgInfo

        val activitiesMap = linkedMapOf<String, ActivityInfo>()
        pkgInfo.activities?.forEach { info ->
            activitiesMap[info.name] = info
        }
        StubRuntimeSession.sourceActivities = activitiesMap
        StubRuntimeSession.sourceApplicationTheme = appInfo.theme

        val ownedAuthorities = linkedSetOf<String>()
        val providers = mutableListOf<ProviderInfo>()
        pkgInfo.providers?.forEach { provider ->
            providers += provider
            provider.authority?.split(';')?.map { it.trim() }?.filter { it.isNotEmpty() }?.forEach {
                ownedAuthorities += it
            }
        }
        StubRuntimeSession.sourceOwnedAuthorities = ownedAuthorities
        StubRuntimeSession.sourceProviders = providers

        val launchIntent = pm.getLaunchIntentForPackage(targetPackageName)
        val resolvedLaunchActivity = launchIntent?.let { intent ->
            val resolvedInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(0L))?.activityInfo
            } else {
                pm.resolveActivity(intent, 0)?.activityInfo
            }
            resolvedInfo?.targetActivity ?: resolvedInfo?.name ?: intent.component?.className
        } ?: pkgInfo.activities?.firstOrNull()?.let { it.targetActivity ?: it.name }

        val factoryName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            appInfo.appComponentFactory
        } else {
            null
        }

        val splitNames = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            appInfo.splitNames?.toList().orEmpty()
        } else {
            emptyList()
        }

        return SourceAppRuntimeInfo(
            packageName = targetPackageName,
            versionCode = pkgInfo.longVersionCode,
            baseApkPath = appInfo.sourceDir,
            splitApkPaths = appInfo.splitSourceDirs?.toList().orEmpty(),
            splitNames = splitNames,
            nativeLibraryDir = appInfo.nativeLibraryDir,
            applicationClassName = appInfo.className,
            appComponentFactory = factoryName,
            launcherActivityName = resolvedLaunchActivity,
            applicationThemeResId = appInfo.theme,
        )
    }

    @Suppress("UNCHECKED_CAST")
    @SuppressLint("PrivateApi")
    private fun prepareSourceRuntimeEnvironment(
        base: Context,
        sourceInfo: SourceAppRuntimeInfo,
        virtualDeviceProfile: VirtualDeviceProfile,
    ) {
        val clonePkg = StubRuntimeSession.clonePackageName
        val sourcePkg = sourceInfo.packageName
        val cloneUid = Process.myUid()
        val userId = cloneUid / 100000

        // (a) Android 15 hidden API exemption FIRST
        HiddenApiBypass.addHiddenApiExemptions("")

        // Snapshot clone's original ApplicationInfo & pre-create clone external dirs BEFORE spoofing package name
        val cloneBaseAppInfo = ApplicationInfo(base.applicationInfo)
        runCatching { base.getExternalFilesDir(null)?.mkdirs() }
        runCatching { base.externalCacheDir?.mkdirs() }

        val storageContext = CloneStoragePolicyContext(
            sourcePackageName = sourcePkg,
            clonePackageName = clonePkg,
            userId = userId,
        )
        val identityContext = CloneIdentityContext(
            sourcePackageName = sourcePkg,
            clonePackageName = clonePkg,
            cloneUid = cloneUid,
        )
        StubRuntimeSession.storagePolicyContext = storageContext
        StubRuntimeSession.identityContext = identityContext

        // (b) Install C-layer arm64-v8a filesystem path redirection hook BEFORE any source DEX/.so loads
        NativeIoHook.install(
            storageContext = storageContext,
            clonePrivateFilesDir = base.filesDir,
        )

        // (c) Install Java/Binder dual-face identity & Android 15 AttributionSource hooks BEFORE source loads
        val sourcePkgInfo = requireNotNull(genuineSourcePackageInfo) {
            "Missing genuine source PackageInfo for $sourcePkg"
        }
        DualFaceBinderHooks.install(
            base = base,
            identity = identityContext,
            storageContext = storageContext,
            virtualDeviceProfile = virtualDeviceProfile,
            genuineSourcePackageInfo = sourcePkgInfo,
            cloneBaseAppInfo = cloneBaseAppInfo,
        )

        // (d) Build ClassLoader & Resources targeting unmodified genuine source APK (+ Split APKs)
        val loadPlan = StubRuntime.resolveSourceApkLoadPlan(sourceInfo)
        val splitDirsArray = loadPlan.splitApkPaths.toTypedArray().takeIf { it.isNotEmpty() }
        val splitNamesArray = loadPlan.splitNames.toTypedArray().takeIf { it.isNotEmpty() }
        Log.i(
            TAG,
            "Resolved source APK load plan for $sourcePkg: codeApks=${loadPlan.codeApkPaths.size}, " +
                "resApks=${loadPlan.resourceApkPaths.size}, libPaths=${loadPlan.nativeLibrarySearchPaths.size}",
        )

        val stubClassLoader = base.classLoader
        StubRuntimeSession.stubClassLoader = stubClassLoader
        val bootClassLoader = ClassLoader.getSystemClassLoader().parent ?: stubClassLoader.parent!!
        var activeClassLoader: ClassLoader = CloneClassLoader(
            sourceDexPath = loadPlan.dexPath,
            sourceLibrarySearchPath = loadPlan.nativeLibrarySearchPath,
            stubClassLoader = stubClassLoader,
            bootClassLoader = bootClassLoader,
        )
        StubRuntimeSession.cloneClassLoader = activeClassLoader

        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val currentActivityThread = AndroidReflection.findMethod(activityThreadClass, "currentActivityThread")!!
            .invoke(null)!!

        val loadedApk = AndroidReflection.getFieldValue(base, "mPackageInfo")
            ?: error("ContextImpl.mPackageInfo not found")
        StubRuntimeSession.loadedApk = loadedApk

        // Patch LoadedApk ApplicationInfo: internal view sees source package & genuine APK paths,
        // while keeping clone's real Linux UID & isolated data directories.
        val loadedAppInfo = AndroidReflection.getFieldValue(loadedApk, "mApplicationInfo") as ApplicationInfo
        val genuineAppInfo = sourcePkgInfo.applicationInfo!!
        loadedAppInfo.packageName = sourcePkg
        loadedAppInfo.processName = sourcePkg
        if (!sourceInfo.applicationClassName.isNullOrBlank()) {
            loadedAppInfo.className = sourceInfo.applicationClassName
        }
        loadedAppInfo.sourceDir = loadPlan.baseApkPath
        loadedAppInfo.publicSourceDir = loadPlan.baseApkPath
        loadedAppInfo.splitSourceDirs = splitDirsArray
        loadedAppInfo.splitPublicSourceDirs = splitDirsArray
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            loadedAppInfo.splitNames = splitNamesArray
        }
        if (!sourceInfo.nativeLibraryDir.isNullOrBlank()) {
            loadedAppInfo.nativeLibraryDir = sourceInfo.nativeLibraryDir
        }
        if (sourceInfo.applicationThemeResId != 0) {
            loadedAppInfo.theme = sourceInfo.applicationThemeResId
        }
        loadedAppInfo.metaData = genuineAppInfo.metaData
        DualFaceBinderHooks.applyIsolatedUidAndDataDirs(loadedAppInfo, cloneUid, cloneBaseAppInfo)
        StubRuntimeSession.stubApplicationInfo = loadedAppInfo

        // Patch LoadedApk package name & register in ActivityThread.mPackages under BOTH clone & source names
        AndroidReflection.setFieldValue(loadedApk, "mPackageName", sourcePkg)
        val mPackages = AndroidReflection.getFieldValue(currentActivityThread, "mPackages")
            as? MutableMap<String, WeakReference<Any>>
        if (mPackages != null) {
            mPackages[clonePkg] = WeakReference(loadedApk)
            mPackages[sourcePkg] = WeakReference(loadedApk)
        }

        // Patch ActivityThread.mBoundApplication.appInfo & processName so framework & packers see consistent source identity
        val boundApp = AndroidReflection.getFieldValue(currentActivityThread, "mBoundApplication")
        if (boundApp != null) {
            AndroidReflection.setFieldValue(boundApp, "appInfo", loadedAppInfo)
            AndroidReflection.setFieldValue(boundApp, "processName", sourcePkg)
        }

        // Patch LoadedApk ClassLoader
        AndroidReflection.setFieldValue(loadedApk, "mClassLoader", activeClassLoader)
        AndroidReflection.setFieldValue(loadedApk, "mDefaultClassLoader", activeClassLoader)

        // Patch LoadedApk APK & Split APK paths + Resources so all base & split resources merge cleanly
        AndroidReflection.setFieldValue(loadedApk, "mAppDir", loadPlan.baseApkPath)
        AndroidReflection.setFieldValue(loadedApk, "mResDir", loadPlan.baseApkPath)
        AndroidReflection.setFieldValue(loadedApk, "mSplitAppDirs", splitDirsArray)
        AndroidReflection.setFieldValue(loadedApk, "mSplitResDirs", splitDirsArray)
        AndroidReflection.setFieldValue(loadedApk, "mSplitNames", splitNamesArray)
        if (!sourceInfo.nativeLibraryDir.isNullOrBlank()) {
            AndroidReflection.setFieldValue(loadedApk, "mLibDir", sourceInfo.nativeLibraryDir)
        }
        AndroidReflection.setFieldValue(loadedApk, "mResources", null)

        val getResourcesMethod = AndroidReflection.findMethod(loadedApk.javaClass, "getResources")
            ?: AndroidReflection.findMethod(loadedApk.javaClass, "getResources", activityThreadClass)
            ?: error("LoadedApk.getResources method not found")
        val sourceResources = if (getResourcesMethod.parameterCount == 0) {
            getResourcesMethod.invoke(loadedApk) as Resources
        } else {
            getResourcesMethod.invoke(loadedApk, currentActivityThread) as Resources
        }

        // Patch ContextImpl: internal getPackageName() -> sourcePkg, opPackageName & AttributionSource -> clonePkg!
        DualFaceBinderHooks.fixContextIdentity(base, identityContext)
        AndroidReflection.setFieldValue(base, "mResources", sourceResources)
        AndroidReflection.setFieldValue(base, "mTheme", null)

        // Instantiate source AppComponentFactory (e.g. iJiami s.h.e.l.l.A) if declared
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !sourceInfo.appComponentFactory.isNullOrBlank()) {
            runCatching {
                val factoryClass = activeClassLoader.loadClass(sourceInfo.appComponentFactory)
                val sourceFactory = factoryClass.getDeclaredConstructor().newInstance() as AppComponentFactory
                StubRuntimeSession.sourceAppComponentFactory = sourceFactory
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val factoryCl = sourceFactory.instantiateClassLoader(activeClassLoader, loadedAppInfo)
                    if (factoryCl != activeClassLoader) {
                        activeClassLoader = factoryCl
                        StubRuntimeSession.cloneClassLoader = factoryCl
                        AndroidReflection.setFieldValue(loadedApk, "mClassLoader", factoryCl)
                        AndroidReflection.setFieldValue(loadedApk, "mDefaultClassLoader", factoryCl)
                    }
                }
                AndroidReflection.setFieldValue(
                    loadedApk,
                    "mAppComponentFactory",
                    DelegatingAppComponentFactory(sourceFactory, stubClassLoader),
                )
            }.onFailure {
                Log.w(TAG, "Source AppComponentFactory ${sourceInfo.appComponentFactory} init warning", it)
            }
        }

        Thread.currentThread().contextClassLoader = activeClassLoader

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
    @SuppressLint("PrivateApi")
    private fun bootstrapSourceApplication(appClassName: String) {
        val base = attachedBaseContext ?: return
        val cl = StubRuntimeSession.activeClassLoader() ?: classLoader
        val sourceFactory = StubRuntimeSession.sourceAppComponentFactory
        val realApp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && sourceFactory != null) {
            runCatching { sourceFactory.instantiateApplication(cl, appClassName) }.getOrNull()
                ?: (cl.loadClass(appClassName).getDeclaredConstructor().newInstance() as Application)
        } else {
            cl.loadClass(appClassName).getDeclaredConstructor().newInstance() as Application
        }

        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val currentActivityThread = AndroidReflection.findMethod(activityThreadClass, "currentActivityThread")!!
            .invoke(null)!!
        val loadedApk = AndroidReflection.getFieldValue(base, "mPackageInfo")

        // Remove StubApplication from ActivityThread & set outerContext before source attachBaseContext
        // so commercial packers (e.g. YiDun / iJiami) never observe StubApplication in ActivityThread state.
        AndroidReflection.findMethod(base.javaClass, "setOuterContext", Context::class.java)
            ?.invoke(base, realApp)
        AndroidReflection.setFieldValue(loadedApk, "mApplication", null)
        AndroidReflection.setFieldValue(currentActivityThread, "mInitialApplication", null)
        val allApps = AndroidReflection.getFieldValue(currentActivityThread, "mAllApplications") as? MutableList<Application>
        allApps?.remove(this)

        // Step 1: Call Application.attach(base) -> triggers packer attachBaseContext()
        // which loads native unpacker (.so) and decrypts real DEX classes into LoadedApk.mClassLoader.
        Log.i(TAG, "Invoking source Application.attach($appClassName)")
        val attachMethod = AndroidReflection.findMethod(Application::class.java, "attach", Context::class.java)
            ?: error("Application.attach(Context) not found")
        attachMethod.invoke(realApp, base)
        Log.i(TAG, "Source Application.attach($appClassName) completed")

        // Refresh active ClassLoader in case packer replaced LoadedApk.mClassLoader during attachBaseContext
        StubRuntimeSession.activeClassLoader()?.let { refreshedCl ->
            StubRuntimeSession.cloneClassLoader = refreshedCl
            Thread.currentThread().contextClassLoader = refreshedCl
        }

        // Step 2: Register realApp in LoadedApk & ActivityThread before ContentProviders & onCreate()
        // Preserve any Application replacement already performed by the packer (e.g. YiDun MyJni.ra)
        val existingLoadedApp = AndroidReflection.getFieldValue(loadedApk, "mApplication") as? Application
        val effectiveApp = existingLoadedApp ?: realApp
        AndroidReflection.setFieldValue(loadedApk, "mApplication", effectiveApp)
        val existingInitialApp = AndroidReflection.getFieldValue(currentActivityThread, "mInitialApplication") as? Application
        if (existingInitialApp == null || existingInitialApp === this) {
            AndroidReflection.setFieldValue(currentActivityThread, "mInitialApplication", effectiveApp)
        }
        AndroidReflection.findMethod(base.javaClass, "setOuterContext", Context::class.java)
            ?.invoke(base, effectiveApp)

        if (allApps != null) {
            allApps.remove(this)
            if (effectiveApp !in allApps) allApps.add(effectiveApp)
        }

        // Step 3: Initialize in-process source ContentProviders (e.g. androidx.startup.InitializationProvider)
        installInProcessSourceProviders(base)

        // Step 4: Invoke realApp.onCreate() (for packers like iJiami/YiDun, delegates to decrypted real Application.onCreate())
        Log.i(TAG, "Invoking source Application.onCreate($appClassName)")
        realApp.onCreate()
        Log.i(TAG, "Source Application.onCreate($appClassName) completed")

        // Capture final mInitialApplication (packer may have replaced itself with decrypted Application)
        val finalApp = AndroidReflection.getFieldValue(currentActivityThread, "mInitialApplication") as? Application
        StubRuntimeSession.sourceApplication = finalApp ?: realApp
    }

    private fun installInProcessSourceProviders(base: Context) {
        val cl = StubRuntimeSession.activeClassLoader() ?: return
        val identity = StubRuntimeSession.identityContext ?: return
        val stubAppInfo = StubRuntimeSession.stubApplicationInfo ?: return

        for (rawProvider in StubRuntimeSession.sourceProviders) {
            // Only initialize providers that belong to the main process (skip remote push/crash sub-processes)
            val proc = rawProvider.processName
            if (!proc.isNullOrEmpty() && proc != identity.sourcePackageName && proc.contains(':')) {
                continue
            }
            // Skip FileProvider subclasses (they don't need eager onCreate side effects)
            if (rawProvider.name.contains("FileProvider", ignoreCase = true)) {
                continue
            }
            runCatching {
                val providerInstance = cl.loadClass(rawProvider.name)
                    .getDeclaredConstructor()
                    .newInstance() as ContentProvider
                val patchedInfo = ProviderInfo(rawProvider).apply {
                    packageName = identity.sourcePackageName
                    applicationInfo = stubAppInfo
                    authority = rawProvider.authority?.split(';')?.joinToString(";") { auth ->
                        StubRuntime.resolveProviderAuthority(
                            authority = auth.trim(),
                            ownedSourceAuthorities = StubRuntimeSession.sourceOwnedAuthorities,
                            context = identity,
                        )
                    }
                }
                providerInstance.attachInfo(base, patchedInfo)
            }.onFailure {
                Log.w(TAG, "Optional source provider ${rawProvider.name} init skipped: ${it.message}")
            }
        }
    }

    private class DelegatingAppComponentFactory(
        private val sourceFactory: AppComponentFactory,
        private val stubClassLoader: ClassLoader,
    ) : AppComponentFactory() {
        @Suppress("UNCHECKED_CAST")
        private inline fun <T> instantiateStubOr(className: String, fallback: () -> T): T {
            return if (className.startsWith("com.infinitecloner.stub.")) {
                stubClassLoader.loadClass(className).getDeclaredConstructor().newInstance() as T
            } else {
                fallback()
            }
        }

        override fun instantiateActivity(cl: ClassLoader, className: String, intent: Intent?): android.app.Activity =
            instantiateStubOr(className) { sourceFactory.instantiateActivity(cl, className, intent) }

        override fun instantiateService(cl: ClassLoader, className: String, intent: Intent?): android.app.Service =
            instantiateStubOr(className) { sourceFactory.instantiateService(cl, className, intent) }

        override fun instantiateReceiver(cl: ClassLoader, className: String, intent: Intent?): android.content.BroadcastReceiver =
            instantiateStubOr(className) { sourceFactory.instantiateReceiver(cl, className, intent) }

        override fun instantiateProvider(cl: ClassLoader, className: String): ContentProvider =
            instantiateStubOr(className) { sourceFactory.instantiateProvider(cl, className) }
    }

    private fun isDiagnosticsProcess(): Boolean {
        return runCatching { Application.getProcessName().endsWith(DIAGNOSTICS_PROCESS_SUFFIX) }
            .getOrDefault(false)
    }

    companion object {
        private const val TAG = "StubApplication"
        private const val CLONE_SEED_ASSET = "ic_clone_seed.json"
        private const val DIAGNOSTICS_PROCESS_SUFFIX = ":diagnostics"
    }
}
