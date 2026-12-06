package com.infinitecloner.stub

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.AttributionSource
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ComponentInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.VersionedPackage
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.IInterface
import android.os.Process
import android.util.Log
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import com.infinitecloner.core.runtime.AttributionSourceEntry
import com.infinitecloner.core.runtime.CloneIdentityContext
import com.infinitecloner.core.runtime.CloneStoragePolicyContext
import com.infinitecloner.core.runtime.DeviceIdentifierCursorDecision
import com.infinitecloner.core.runtime.DeviceIdentifierDecision
import com.infinitecloner.core.runtime.PackageQueryResolution
import com.infinitecloner.core.runtime.StubRuntime
import com.infinitecloner.core.runtime.VirtualDeviceProfile
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy

internal object DualFaceBinderHooks {
    private const val TAG = "DualFaceBinderHooks"

    @Volatile
    private var installed = false

    private val SYSTEM_SERVICES_TO_HOOK = listOf(
        "activity",
        "activity_task",
        "notification",
        "location",
        "appops",
        "content",
        "mount",
        "permissionmgr",
        "audio",
        "media_projection",
        "alarm",
        "jobscheduler",
        "wifi",
        "connectivity",
        "phone",
        "window",
        "input_method",
        "clipboard",
        "vibrator_manager",
        "sensor_privacy",
        "webviewupdate",
        "autofill",
        "content_capture",
        "textclassification",
        "textservices",
        "user",
        "account",
        "device_policy",
        "power",
        "telephony.registry",
        "media.camera",
        "telephony_ims",
        "statusbar",
        "display",
        "dropbox",
        "usagestats",
        "media_session",
        "shortcut",
        "device_identifiers",
    )

    fun install(
        base: Context,
        identity: CloneIdentityContext,
        storageContext: CloneStoragePolicyContext,
        virtualDeviceProfile: VirtualDeviceProfile,
        genuineSourcePackageInfo: PackageInfo,
        cloneBaseAppInfo: ApplicationInfo,
    ) {
        if (installed) return
        installed = true

        // 1. Hook IPackageManager (ActivityThread.sPackageManager + Context.packageManager.mPM + ServiceManager)
        hookPackageManager(base, identity, genuineSourcePackageInfo, cloneBaseAppInfo)

        // 2. Hook ActivityManager & ActivityTaskManager cached singletons
        hookActivityManagerSingletons(identity, storageContext, virtualDeviceProfile)

        // 3. Hook PermissionManager, NotificationManager, WindowManager, Settings & cached providers
        hookCachedStaticServices(identity, storageContext, virtualDeviceProfile)

        // 4. Hook ServiceManager.sCache entries so all newly fetched managers use our dual-face proxy
        hookServiceManagerCache(identity, storageContext, virtualDeviceProfile)

        Log.i(
            TAG,
            "Dual-face Binder & VirtualDeviceProfile hooks installed: source=${identity.sourcePackageName}, clone=${identity.clonePackageName}, uid=${identity.cloneUid}",
        )
    }

    fun patchApplicationInfoForInternalView(
        sourceAppInfo: ApplicationInfo,
        identity: CloneIdentityContext,
        cloneBaseAppInfo: ApplicationInfo,
    ): ApplicationInfo {
        return ApplicationInfo(sourceAppInfo).apply {
            packageName = identity.sourcePackageName
            applyIsolatedUidAndDataDirs(this, identity.cloneUid, cloneBaseAppInfo)
        }
    }

    fun applyIsolatedUidAndDataDirs(
        target: ApplicationInfo,
        cloneUid: Int,
        cloneBaseAppInfo: ApplicationInfo,
    ) {
        target.uid = cloneUid
        target.dataDir = cloneBaseAppInfo.dataDir
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            target.deviceProtectedDataDir = cloneBaseAppInfo.deviceProtectedDataDir
            AndroidReflection.setFieldValue(
                target,
                "credentialProtectedDataDir",
                AndroidReflection.getFieldValue(cloneBaseAppInfo, "credentialProtectedDataDir"),
            )
        }
    }

    fun fixContextIdentity(context: Context?, identity: CloneIdentityContext) {
        if (context == null) return
        AndroidReflection.setFieldValue(context, "mBasePackageName", identity.sourcePackageName)
        AndroidReflection.setFieldValue(context, "mOpPackageName", identity.clonePackageName)
        fixAttributionSourceInPlace(
            AndroidReflection.getFieldValue(context, "mAttributionSource"),
            identity,
        )
    }

    fun fixAttributionSourceInPlace(obj: Any?, identity: CloneIdentityContext) {
        if (obj == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        when {
            obj is AttributionSource -> {
                val state = AndroidReflection.getFieldValue(obj, "mAttributionSourceState")
                fixAttributionSourceStateInPlace(state, identity)
            }
            obj.javaClass.name == "android.content.AttributionSourceState" -> {
                fixAttributionSourceStateInPlace(obj, identity)
            }
            obj is Array<*> -> {
                for (elem in obj) fixAttributionSourceInPlace(elem, identity)
            }
            obj is Iterable<*> -> {
                for (elem in obj) fixAttributionSourceInPlace(elem, identity)
            }
        }
    }

    private fun fixAttributionSourceStateInPlace(state: Any?, identity: CloneIdentityContext) {
        if (state == null) return
        val uid = AndroidReflection.getFieldValue(state, "uid") as? Int ?: -1
        val pkg = AndroidReflection.getFieldValue(state, "packageName") as? String
        val resolved = StubRuntime.resolveAttributionChain(
            chain = listOf(AttributionSourceEntry(uid = uid, packageName = pkg)),
            context = identity,
        ).first().packageName
        if (resolved != pkg) {
            AndroidReflection.setFieldValue(state, "packageName", resolved)
        }
        val nextArr = AndroidReflection.getFieldValue(state, "next") as? Array<*>
        if (nextArr != null) {
            for (child in nextArr) {
                fixAttributionSourceStateInPlace(child, identity)
            }
        }
    }

    @SuppressLint("PrivateApi")
    private fun hookPackageManager(
        base: Context,
        identity: CloneIdentityContext,
        genuineSourcePackageInfo: PackageInfo,
        cloneBaseAppInfo: ApplicationInfo,
    ) {
        runCatching {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val getPmMethod = AndroidReflection.findMethod(activityThreadClass, "getPackageManager")
            val rawPm = getPmMethod?.invoke(null) as? IInterface ?: return

            val pmIface = Class.forName("android.content.pm.IPackageManager")
            val handler = PackageManagerInvocationHandler(
                target = rawPm,
                identity = identity,
                genuineSourcePackageInfo = genuineSourcePackageInfo,
                cloneBaseAppInfo = cloneBaseAppInfo,
            )
            val proxyPm = Proxy.newProxyInstance(
                pmIface.classLoader,
                arrayOf(pmIface),
                handler,
            )

            val sPmField = AndroidReflection.findField(activityThreadClass, "sPackageManager")
            sPmField?.set(null, proxyPm)

            val appPm = base.packageManager
            AndroidReflection.setFieldValue(appPm, "mPM", proxyPm)
        }.onFailure {
            Log.w(TAG, "Failed hooking IPackageManager", it)
        }
    }

    @SuppressLint("PrivateApi")
    private fun hookActivityManagerSingletons(
        identity: CloneIdentityContext,
        storageContext: CloneStoragePolicyContext,
        virtualDeviceProfile: VirtualDeviceProfile,
    ) {
        // ActivityManager.IActivityManagerSingleton
        runCatching {
            val singleton = AndroidReflection.findField(ActivityManager::class.java, "IActivityManagerSingleton")
                ?.get(null)
            if (singleton != null) {
                val getMethod = AndroidReflection.findMethod(singleton.javaClass, "get")
                val rawAm = getMethod?.invoke(singleton)
                if (rawAm != null) {
                    val amIface = Class.forName("android.app.IActivityManager")
                    val proxyAm = wrapInterface(rawAm, amIface, identity, storageContext, virtualDeviceProfile)
                    AndroidReflection.setFieldValue(singleton, "mInstance", proxyAm)
                }
            }
        }.onFailure { Log.w(TAG, "Failed hooking IActivityManagerSingleton", it) }

        // ActivityTaskManager.IActivityTaskManagerSingleton
        runCatching {
            val atmClass = Class.forName("android.app.ActivityTaskManager")
            val singleton = AndroidReflection.findField(atmClass, "IActivityTaskManagerSingleton")
                ?.get(null)
            if (singleton != null) {
                val getMethod = AndroidReflection.findMethod(singleton.javaClass, "get")
                val rawAtm = getMethod?.invoke(singleton)
                if (rawAtm != null) {
                    val atmIface = Class.forName("android.app.IActivityTaskManager")
                    val proxyAtm = wrapInterface(rawAtm, atmIface, identity, storageContext, virtualDeviceProfile)
                    AndroidReflection.setFieldValue(singleton, "mInstance", proxyAtm)
                }
            }
        }.onFailure { Log.w(TAG, "Failed hooking IActivityTaskManagerSingleton", it) }
    }

    @SuppressLint("PrivateApi")
    private fun hookCachedStaticServices(
        identity: CloneIdentityContext,
        storageContext: CloneStoragePolicyContext,
        virtualDeviceProfile: VirtualDeviceProfile,
    ) {
        // ActivityThread.sPermissionManager
        runCatching {
            val atClass = Class.forName("android.app.ActivityThread")
            val getPermMethod = AndroidReflection.findMethod(atClass, "getPermissionManager")
            val rawPerm = getPermMethod?.invoke(null)
            if (rawPerm != null) {
                val permIface = Class.forName("android.permission.IPermissionManager")
                val proxyPerm = wrapInterface(rawPerm, permIface, identity, storageContext, virtualDeviceProfile)
                AndroidReflection.findField(atClass, "sPermissionManager")?.set(null, proxyPerm)
            }
        }.onFailure { Log.w(TAG, "Failed hooking sPermissionManager", it) }

        // NotificationManager.sService
        runCatching {
            val getService = AndroidReflection.findMethod(NotificationManager::class.java, "getService")
            val rawNm = getService?.invoke(null)
            if (rawNm != null) {
                val nmIface = Class.forName("android.app.INotificationManager")
                val proxyNm = wrapInterface(rawNm, nmIface, identity, storageContext, virtualDeviceProfile)
                AndroidReflection.findField(NotificationManager::class.java, "sService")?.set(null, proxyNm)
            }
        }.onFailure { Log.w(TAG, "Failed hooking NotificationManager.sService", it) }

        // WindowManagerGlobal.sWindowManagerService & sWindowSession
        runCatching {
            val wmgClass = Class.forName("android.view.WindowManagerGlobal")
            val getWms = AndroidReflection.findMethod(wmgClass, "getWindowManagerService")
            val rawWms = getWms?.invoke(null)
            if (rawWms != null) {
                val wmsIface = Class.forName("android.view.IWindowManager")
                val proxyWms = wrapInterface(rawWms, wmsIface, identity, storageContext, virtualDeviceProfile)
                AndroidReflection.findField(wmgClass, "sWindowManagerService")?.set(null, proxyWms)
            }
            val sSessionField = AndroidReflection.findField(wmgClass, "sWindowSession")
            val rawSession = sSessionField?.get(null)
            if (rawSession != null && !Proxy.isProxyClass(rawSession.javaClass)) {
                val wsIface = Class.forName("android.view.IWindowSession")
                sSessionField.set(null, wrapInterface(rawSession, wsIface, identity, storageContext, virtualDeviceProfile))
            }
        }.onFailure { Log.w(TAG, "Failed hooking WindowManagerGlobal", it) }

        // Android 14/15 IInputMethodManagerGlobalInvoker.sServiceCache (if already cached)
        runCatching {
            val invokerClass = Class.forName("android.view.inputmethod.IInputMethodManagerGlobalInvoker")
            val cacheField = AndroidReflection.findField(invokerClass, "sServiceCache")
            val rawImm = cacheField?.get(null)
            if (rawImm != null && !Proxy.isProxyClass(rawImm.javaClass)) {
                val immIface = Class.forName("com.android.internal.view.IInputMethodManager")
                cacheField.set(null, wrapInterface(rawImm, immIface, identity, storageContext, virtualDeviceProfile))
            }
        }.onFailure { Log.w(TAG, "Failed hooking IInputMethodManagerGlobalInvoker", it) }

        // Wrap any already-cached Settings ContentProviderProxy instances & clear stale Settings.Secure cache
        runCatching {
            val cpIface = Class.forName("android.content.IContentProvider")
            val settingsClasses = listOf(
                "android.provider.Settings\$Global",
                "android.provider.Settings\$Secure",
                "android.provider.Settings\$System",
            )
            for (clsName in settingsClasses) {
                runCatching {
                    val cls = Class.forName(clsName)
                    val cache = AndroidReflection.findField(cls, "sNameValueCache")?.get(null) ?: return@runCatching
                    if (clsName.endsWith("\$Secure")) {
                        (AndroidReflection.getFieldValue(cache, "mValues") as? MutableMap<*, *>)?.clear()
                        AndroidReflection.setFieldValue(cache, "mGenerationTracker", null)
                    }
                    val holder = AndroidReflection.getFieldValue(cache, "mProviderHolder") ?: return@runCatching
                    val rawCp = AndroidReflection.getFieldValue(holder, "mContentProvider") ?: return@runCatching
                    if (!Proxy.isProxyClass(rawCp.javaClass)) {
                        AndroidReflection.setFieldValue(
                            holder,
                            "mContentProvider",
                            wrapInterface(rawCp, cpIface, identity, storageContext, virtualDeviceProfile),
                        )
                    }
                }
            }
        }.onFailure { Log.w(TAG, "Failed wrapping cached Settings providers", it) }

        // Wrap any IContentProvider already cached in ActivityThread.mProviderMap
        runCatching {
            val cpIface = Class.forName("android.content.IContentProvider")
            val atClass = Class.forName("android.app.ActivityThread")
            val currentAt = AndroidReflection.findMethod(atClass, "currentActivityThread")?.invoke(null) ?: return@runCatching
            val providerMap = AndroidReflection.getFieldValue(currentAt, "mProviderMap") as? Map<*, *> ?: return@runCatching
            for (record in providerMap.values) {
                if (record == null) continue
                val rawCp = AndroidReflection.getFieldValue(record, "mProvider") ?: continue
                if (!Proxy.isProxyClass(rawCp.javaClass)) {
                    AndroidReflection.setFieldValue(
                        record,
                        "mProvider",
                        wrapInterface(rawCp, cpIface, identity, storageContext, virtualDeviceProfile),
                    )
                }
            }
        }.onFailure { Log.w(TAG, "Failed wrapping ActivityThread.mProviderMap", it) }
    }

    @Suppress("UNCHECKED_CAST")
    @SuppressLint("PrivateApi")
    private fun hookServiceManagerCache(
        identity: CloneIdentityContext,
        storageContext: CloneStoragePolicyContext,
        virtualDeviceProfile: VirtualDeviceProfile,
    ) {
        runCatching {
            val smClass = Class.forName("android.os.ServiceManager")
            val getServiceMethod = AndroidReflection.findMethod(smClass, "getService", String::class.java) ?: return
            val sCacheField = AndroidReflection.findField(smClass, "sCache") ?: return
            val sCache = sCacheField.get(null) as? MutableMap<String, IBinder> ?: return

            for (serviceName in SYSTEM_SERVICES_TO_HOOK) {
                runCatching {
                    val rawBinder = sCache[serviceName] ?: (getServiceMethod.invoke(null, serviceName) as? IBinder)
                    if (rawBinder != null && !Proxy.isProxyClass(rawBinder.javaClass)) {
                        val proxyBinder = Proxy.newProxyInstance(
                            IBinder::class.java.classLoader,
                            arrayOf(IBinder::class.java),
                            BinderProxyHandler(rawBinder, identity, storageContext, virtualDeviceProfile),
                        ) as IBinder
                        sCache[serviceName] = proxyBinder
                    }
                }
            }
        }.onFailure {
            Log.w(TAG, "Failed hooking ServiceManager.sCache", it)
        }
    }

    private fun wrapInterface(
        rawService: Any,
        ifaceClass: Class<*>,
        identity: CloneIdentityContext,
        storageContext: CloneStoragePolicyContext,
        virtualDeviceProfile: VirtualDeviceProfile,
    ): Any {
        if (Proxy.isProxyClass(rawService.javaClass)) return rawService
        return Proxy.newProxyInstance(
            ifaceClass.classLoader,
            arrayOf(ifaceClass),
            SystemServiceInvocationHandler(
                target = rawService,
                ifaceName = ifaceClass.name,
                identity = identity,
                storageContext = storageContext,
                virtualDeviceProfile = virtualDeviceProfile,
            ),
        )
    }

    private class BinderProxyHandler(
        private val rawBinder: IBinder,
        private val identity: CloneIdentityContext,
        private val storageContext: CloneStoragePolicyContext,
        private val virtualDeviceProfile: VirtualDeviceProfile,
    ) : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            if (method.name == "queryLocalInterface" && args != null && args.size == 1 && args[0] is String) {
                val descriptor = args[0] as String
                val stubInterface = runCatching { Class.forName(descriptor) }.getOrNull()
                if (stubInterface != null && stubInterface.isInterface) {
                    val stubClass = runCatching { Class.forName("$descriptor\$Stub") }.getOrNull()
                    val asInterface = stubClass?.let {
                        AndroidReflection.findMethod(it, "asInterface", IBinder::class.java)
                    }
                    val realService = asInterface?.invoke(null, rawBinder)
                    if (realService != null) {
                        return wrapInterface(realService, stubInterface, identity, storageContext, virtualDeviceProfile)
                    }
                }
            }
            return invokeSafely(rawBinder, method, args)
        }
    }

    private class PackageManagerInvocationHandler(
        private val target: Any,
        private val identity: CloneIdentityContext,
        private val genuineSourcePackageInfo: PackageInfo,
        private val cloneBaseAppInfo: ApplicationInfo,
    ) : InvocationHandler {

        @Suppress("DEPRECATION")
        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            val name = method.name
            val mutableArgs: Array<Any?>? = args?.let { src -> Array(src.size) { idx -> src[idx] } }

            if (name == "getPackagesForUid" && mutableArgs != null && mutableArgs.isNotEmpty() && mutableArgs[0] == identity.cloneUid) {
                return arrayOf(identity.sourcePackageName)
            }
            if (name == "getNameForUid" && mutableArgs != null && mutableArgs.isNotEmpty() && mutableArgs[0] == identity.cloneUid) {
                return identity.sourcePackageName
            }
            if (name == "setComponentEnabledSetting" || name == "setComponentEnabledSettings") {
                val targetsSourceComponent = mutableArgs?.any { arg ->
                    arg is ComponentName &&
                        (arg.packageName == identity.sourcePackageName || arg.packageName == identity.clonePackageName)
                } == true
                if (targetsSourceComponent || name == "setComponentEnabledSettings") {
                    return null
                }
            }
            if (name == "hasSigningCertificateByUid" && mutableArgs != null && mutableArgs.isNotEmpty() && mutableArgs[0] == identity.cloneUid) {
                val genuineUid = genuineSourcePackageInfo.applicationInfo?.uid
                if (genuineUid != null && genuineUid > 0) {
                    mutableArgs[0] = genuineUid
                }
            }

            if (mutableArgs != null) {
                for (i in mutableArgs.indices) {
                    val arg = mutableArgs[i]
                    when {
                        arg is String -> {
                            mutableArgs[i] = StubRuntime.resolveSystemServiceCallerPackage(
                                serviceInterface = "android.content.pm.IPackageManager",
                                methodName = name,
                                passedPackageName = arg,
                                context = identity,
                            )
                        }
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && arg is VersionedPackage -> {
                            if (StubRuntime.resolvePackageInfoQuery(arg.packageName, identity) is PackageQueryResolution.SpoofAsSource) {
                                mutableArgs[i] = VersionedPackage(identity.sourcePackageName, arg.longVersionCode)
                            }
                        }
                        arg is ComponentName -> {
                            if (arg.packageName == identity.clonePackageName &&
                                !arg.className.startsWith("com.infinitecloner.stub.")
                            ) {
                                mutableArgs[i] = ComponentName(identity.sourcePackageName, arg.className)
                            }
                        }
                        else -> fixAttributionSourceInPlace(arg, identity)
                    }
                }
            }

            val result = invokeSafely(target, method, mutableArgs)

            return when {
                result is PackageInfo &&
                    StubRuntime.resolvePackageInfoQuery(result.packageName, identity) is PackageQueryResolution.SpoofAsSource -> {
                    patchPackageInfoForInternalView(result)
                }
                result is ApplicationInfo &&
                    StubRuntime.resolvePackageInfoQuery(result.packageName, identity) is PackageQueryResolution.SpoofAsSource -> {
                    patchApplicationInfoForInternalView(result, identity, cloneBaseAppInfo)
                }
                result is ComponentInfo &&
                    result.applicationInfo != null &&
                    StubRuntime.resolvePackageInfoQuery(result.applicationInfo.packageName, identity) is PackageQueryResolution.SpoofAsSource -> {
                    result.applicationInfo = patchApplicationInfoForInternalView(
                        result.applicationInfo,
                        identity,
                        cloneBaseAppInfo,
                    )
                    result
                }
                else -> result
            }
        }

        @Suppress("DEPRECATION")
        private fun patchPackageInfoForInternalView(info: PackageInfo): PackageInfo {
            info.packageName = identity.sourcePackageName
            if (info.signatures.isNullOrEmpty() && !genuineSourcePackageInfo.signatures.isNullOrEmpty()) {
                info.signatures = genuineSourcePackageInfo.signatures
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                info.signingInfo == null &&
                genuineSourcePackageInfo.signingInfo != null
            ) {
                info.signingInfo = genuineSourcePackageInfo.signingInfo
            }
            info.applicationInfo?.let { appInfo ->
                info.applicationInfo = patchApplicationInfoForInternalView(appInfo, identity, cloneBaseAppInfo)
            }
            return info
        }
    }

    private class SystemServiceInvocationHandler(
        private val target: Any,
        private val ifaceName: String,
        private val identity: CloneIdentityContext,
        private val storageContext: CloneStoragePolicyContext,
        private val virtualDeviceProfile: VirtualDeviceProfile,
    ) : InvocationHandler {

        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            val methodName = method.name
            val mutableArgs: Array<Any?>? = args?.let { src -> Array(src.size) { idx -> src[idx] } }

            // Intercept device hardware serial service calls (GPS & motion sensors pass through untouched)
            if (ifaceName.endsWith("IDeviceIdentifiersPolicyService")) {
                val decision = StubRuntime.resolveDeviceIdentifierServiceCall(
                    serviceInterface = ifaceName,
                    methodName = methodName,
                    profile = virtualDeviceProfile,
                )
                if (decision is DeviceIdentifierDecision.SpoofString) {
                    return decision.value
                }
            }

            // Intercept Settings.Secure.ANDROID_ID and vivo OriginOS IdProvider (OAID/VAID/AAID/UDID)
            if (ifaceName.endsWith("IContentProvider") && mutableArgs != null) {
                interceptContentProviderDeviceIdentifiers(methodName, mutableArgs)?.let { spoofed ->
                    return spoofed
                }
            }

            if (mutableArgs != null) {
                for (i in mutableArgs.indices) {
                    val arg = mutableArgs[i]
                    when {
                        arg is String -> {
                            if (ifaceName.endsWith("IStorageManager") && methodName == "mkdirs" && arg.startsWith("/")) {
                                mutableArgs[i] = StubRuntime.resolveStoragePath(arg, storageContext).resolvedPath
                            } else {
                                mutableArgs[i] = StubRuntime.resolveSystemServiceCallerPackage(
                                    serviceInterface = ifaceName,
                                    methodName = methodName,
                                    passedPackageName = arg,
                                    context = identity,
                                )
                            }
                        }
                        arg is Intent -> {
                            mutableArgs[i] = rewriteIntentForSystemService(methodName, arg)
                        }
                        arg is Array<*> && arg.isArrayOf<Intent>() -> {
                            @Suppress("UNCHECKED_CAST")
                            val intents = (arg as Array<Intent>).copyOf()
                            for (idx in intents.indices) {
                                intents[idx] = rewriteIntentForSystemService(methodName, intents[idx])
                            }
                            mutableArgs[i] = intents
                        }
                        arg is WindowManager.LayoutParams -> {
                            if (arg.packageName == identity.sourcePackageName) {
                                arg.packageName = identity.clonePackageName
                            }
                        }
                        arg is EditorInfo -> {
                            if (arg.packageName == identity.sourcePackageName) {
                                arg.packageName = identity.clonePackageName
                            }
                        }
                        arg is ComponentName -> {
                            if (ifaceName.endsWith("IActivityManager") &&
                                (methodName == "setServiceForeground" || methodName == "stopServiceToken")
                            ) {
                                if (arg.packageName == identity.sourcePackageName ||
                                    (arg.packageName == identity.clonePackageName &&
                                        !arg.className.startsWith("com.infinitecloner.stub."))
                                ) {
                                    mutableArgs[i] = ComponentName(
                                        identity.clonePackageName,
                                        StubProxyService::class.java.name,
                                    )
                                }
                            } else if (arg.packageName == identity.sourcePackageName) {
                                // Align caller ComponentName package (e.g. IAutoFillManager.addClient/startSession,
                                // IContentCaptureManager, etc.) so oneway system services don't reject with
                                // SecurityException and leave SyncResultReceiver blocking the main thread for 5s.
                                mutableArgs[i] = ComponentName(identity.clonePackageName, arg.className)
                            }
                        }
                        else -> fixAttributionSourceInPlace(arg, identity)
                    }
                }
            }

            // Intercept IActivityManager.getContentProvider for source-owned authorities so FileProvider
            // or source provider queries resolve cleanly against the clone's declared StubProxyProvider.
            if (ifaceName.endsWith("IActivityManager") && methodName.startsWith("getContentProvider") && mutableArgs != null) {
                for (i in mutableArgs.indices) {
                    val arg = mutableArgs[i] as? String ?: continue
                    if (arg in StubRuntimeSession.sourceOwnedAuthorities) {
                        mutableArgs[i] = "${identity.clonePackageName}.proxy"
                    }
                }
            }

            val result = invokeSafely(target, method, mutableArgs)

            // Wrap IContentProvider inside ContentProviderHolder returned by IActivityManager.getContentProvider*
            // so every ContentProviderProxy call (Settings, vivo IdProvider, MediaStore, SAF, etc.) aligns AttributionSource
            // and intercepts ANDROID_ID / OAID.
            if (result != null &&
                ifaceName.endsWith("IActivityManager") &&
                methodName.startsWith("getContentProvider")
            ) {
                wrapContentProviderHolder(result, identity, storageContext, virtualDeviceProfile)
            }

            // Wrap IWindowSession returned by IWindowManager.openSession so LayoutParams.packageName aligns to clonePkg
            if (result != null &&
                ifaceName.endsWith("IWindowManager") &&
                methodName == "openSession"
            ) {
                val wsIface = runCatching { Class.forName("android.view.IWindowSession") }.getOrNull()
                if (wsIface != null) {
                    return wrapInterface(result, wsIface, identity, storageContext, virtualDeviceProfile)
                }
            }

            return result
        }

        private fun interceptContentProviderDeviceIdentifiers(
            methodName: String,
            args: Array<Any?>,
        ): Any? {
            if (methodName == "call") {
                val (authority, callMethod, key) = when {
                    args.size >= 5 -> Triple(
                        args[args.size - 4] as? String,
                        args[args.size - 3] as? String,
                        args[args.size - 2] as? String,
                    )
                    args.size == 4 -> Triple(null, args[1] as? String, args[2] as? String)
                    else -> Triple(null, null, null)
                }
                val decision = StubRuntime.resolveSettingsCall(
                    authority = authority,
                    method = callMethod,
                    key = key,
                    profile = virtualDeviceProfile,
                )
                if (decision is DeviceIdentifierDecision.SpoofString) {
                    return Bundle().apply { putString("value", decision.value) }
                }
                return null
            }

            if (methodName == "query") {
                val uri = args.firstOrNull { it is Uri } as? Uri ?: return null
                @Suppress("UNCHECKED_CAST")
                val projection = (args.firstOrNull { it is Array<*> && it.isArrayOf<String>() } as? Array<String>)?.toList()
                val queryArgs = args.firstOrNull { it is Bundle } as? Bundle
                val selection = queryArgs?.getString(ContentResolver.QUERY_ARG_SQL_SELECTION)
                val selectionArgs = queryArgs?.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS)?.toList()

                return when (
                    val decision = StubRuntime.resolveDeviceIdentifierQuery(
                        authority = uri.authority,
                        path = uri.path,
                        selection = selection,
                        selectionArgs = selectionArgs,
                        projection = projection,
                        profile = virtualDeviceProfile,
                    )
                ) {
                    is DeviceIdentifierCursorDecision.SpoofRow -> {
                        MatrixCursor(decision.columns.toTypedArray(), 1).apply {
                            addRow(decision.values.toTypedArray())
                        }
                    }
                    is DeviceIdentifierCursorDecision.SpoofEmpty -> {
                        MatrixCursor(decision.columns.toTypedArray(), 0)
                    }
                    DeviceIdentifierCursorDecision.PassThrough -> null
                }
            }

            return null
        }

        private fun wrapContentProviderHolder(
            holder: Any,
            identity: CloneIdentityContext,
            storageContext: CloneStoragePolicyContext,
            virtualDeviceProfile: VirtualDeviceProfile,
        ) {
            runCatching {
                val rawProvider = AndroidReflection.getFieldValue(holder, "provider") ?: return
                if (Proxy.isProxyClass(rawProvider.javaClass)) return
                val cpIface = Class.forName("android.content.IContentProvider")
                val wrapped = wrapInterface(rawProvider, cpIface, identity, storageContext, virtualDeviceProfile)
                AndroidReflection.setFieldValue(holder, "provider", wrapped)
            }.onFailure {
                Log.w(TAG, "Failed wrapping ContentProviderHolder.provider", it)
            }
        }

        private fun rewriteIntentForSystemService(methodName: String, intent: Intent): Intent {
            return when {
                methodName.startsWith("startActivity") || methodName.startsWith("getIntentSender") -> {
                    val rewritten = CloneIntentRewriter.wrapIfNeeded(intent)
                    StubProxyProvider.rewriteOutgoingIntentUris(rewritten)
                }
                methodName.startsWith("startService") ||
                    methodName.startsWith("bindService") ||
                    methodName.startsWith("bindIsolatedService") ||
                    methodName.startsWith("stopService") -> {
                    CloneServiceBridge.wrapServiceIntentIfNeeded(intent)
                }
                else -> intent
            }
        }
    }

    private fun invokeSafely(target: Any, method: Method, args: Array<out Any?>?): Any? {
        return try {
            if (args == null) method.invoke(target) else method.invoke(target, *args)
        } catch (e: InvocationTargetException) {
            throw e.targetException ?: e
        }
    }
}
