package com.infinitecloner.stub

import android.app.Activity
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import com.infinitecloner.core.runtime.StubRuntime
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap

class StubProxyActivityTranslucent : StubProxyActivity()

internal object CloneServiceBridge {
    private const val TAG = "CloneServiceBridge"
    const val EXTRA_TARGET_SERVICE_INTENT = "com.infinitecloner.stub.EXTRA_TARGET_SERVICE_INTENT"

    private val STUB_SERVICES = setOf(
        StubProxyService::class.java.name,
        StubProxyService1::class.java.name,
    )

    fun wrapServiceIntentIfNeeded(intent: Intent): Intent {
        if (intent.hasExtra(EXTRA_TARGET_SERVICE_INTENT)) return intent
        val clonePkg = StubRuntimeSession.clonePackageName
        val targetPkg = StubRuntimeSession.targetPackageName ?: return intent

        val component = intent.component
        val targetClassName = when {
            component != null && (component.packageName == targetPkg || component.packageName == clonePkg) -> {
                if (component.className in STUB_SERVICES) return intent
                resolveFullClassName(targetPkg, component.className)
            }
            component == null && (intent.`package` == targetPkg || intent.`package` == clonePkg) -> {
                // Implicit service intent scoped to source package; resolve from source services table if possible
                resolveImplicitSourceService(intent) ?: return intent
            }
            else -> return intent
        }

        val cleanTarget = Intent(intent).apply {
            setComponent(ComponentName(targetPkg, targetClassName))
        }
        return Intent().apply {
            setClassName(clonePkg, StubProxyService::class.java.name)
            putExtra(EXTRA_TARGET_SERVICE_INTENT, cleanTarget)
        }
    }

    @Suppress("DEPRECATION")
    fun unwrapServiceIntent(proxyIntent: Intent?): Intent? {
        if (proxyIntent == null) return null
        proxyIntent.setExtrasClassLoader(StubRuntimeSession.activeClassLoader() ?: javaClass.classLoader)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            proxyIntent.getParcelableExtra(EXTRA_TARGET_SERVICE_INTENT, Intent::class.java)
        } else {
            proxyIntent.getParcelableExtra(EXTRA_TARGET_SERVICE_INTENT)
        }
    }

    private fun resolveImplicitSourceService(intent: Intent): String? {
        val action = intent.action ?: return null
        return StubRuntimeSession.sourceServiceActions[action]
    }

    private fun resolveFullClassName(pkg: String, rawClassName: String): String {
        return when {
            rawClassName.startsWith(".") -> "$pkg$rawClassName"
            '.' !in rawClassName -> "$pkg.$rawClassName"
            else -> rawClassName
        }
    }
}

open class StubProxyService : Service() {
    private val hostedServices = ConcurrentHashMap<String, Service>()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val targetIntent = CloneServiceBridge.unwrapServiceIntent(intent) ?: return START_NOT_STICKY
        val targetClass = targetIntent.component?.className ?: return START_NOT_STICKY
        val service = getOrCreateHostedService(targetClass) ?: return START_NOT_STICKY
        return runCatching {
            service.onStartCommand(targetIntent, flags, startId)
        }.onFailure {
            Log.e(TAG, "Hosted service $targetClass onStartCommand failed", it)
        }.getOrDefault(START_NOT_STICKY)
    }

    override fun onBind(intent: Intent?): IBinder? {
        val targetIntent = CloneServiceBridge.unwrapServiceIntent(intent) ?: return null
        val targetClass = targetIntent.component?.className ?: return null
        val service = getOrCreateHostedService(targetClass) ?: return null
        return runCatching {
            service.onBind(targetIntent)
        }.onFailure {
            Log.e(TAG, "Hosted service $targetClass onBind failed", it)
        }.getOrNull()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        val targetIntent = CloneServiceBridge.unwrapServiceIntent(intent) ?: return super.onUnbind(intent)
        val targetClass = targetIntent.component?.className ?: return super.onUnbind(intent)
        val service = hostedServices[targetClass] ?: return super.onUnbind(intent)
        return runCatching { service.onUnbind(targetIntent) }.getOrDefault(false)
    }

    override fun onDestroy() {
        for ((name, service) in hostedServices) {
            runCatching { service.onDestroy() }
                .onFailure { Log.w(TAG, "Hosted service $name onDestroy failed", it) }
        }
        hostedServices.clear()
        super.onDestroy()
    }

    private fun getOrCreateHostedService(className: String): Service? {
        hostedServices[className]?.let { return it }
        return try {
            val cl = StubRuntimeSession.activeClassLoader() ?: classLoader
            val instance = cl.loadClass(className).getDeclaredConstructor().newInstance() as Service
            attachHostedService(instance, className)
            instance.onCreate()
            hostedServices[className] = instance
            instance
        } catch (t: Throwable) {
            Log.e(TAG, "Failed instantiating hosted service $className", t)
            null
        }
    }

    private fun attachHostedService(target: Service, className: String) {
        val activityThread = AndroidReflection.getFieldValue(this, "mThread")
        val token = AndroidReflection.getFieldValue(this, "mToken")
        val am = AndroidReflection.getFieldValue(this, "mActivityManager")
        val app = StubRuntimeSession.sourceApplication ?: application
        val attachMethod = AndroidReflection.findMethod(
            Service::class.java,
            "attach",
            Context::class.java,
            Class.forName("android.app.ActivityThread"),
            String::class.java,
            IBinder::class.java,
            android.app.Application::class.java,
            Object::class.java,
        )
        if (attachMethod != null) {
            attachMethod.invoke(target, baseContext, activityThread, className, token, app, am)
        } else {
            AndroidReflection.findMethod(
                android.content.ContextWrapper::class.java,
                "attachBaseContext",
                Context::class.java,
            )?.invoke(target, baseContext)
        }
    }

    companion object {
        private const val TAG = "StubProxyService"
    }
}

class StubProxyService1 : StubProxyService()

class StubProxyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val targetClass = intent.getStringExtra(EXTRA_TARGET_RECEIVER) ?: return
        runCatching {
            val cl = StubRuntimeSession.activeClassLoader() ?: context.classLoader
            val receiver = cl.loadClass(targetClass).getDeclaredConstructor().newInstance() as BroadcastReceiver
            receiver.onReceive(context, intent)
        }.onFailure {
            Log.e(TAG, "Hosted receiver $targetClass onReceive failed", it)
        }
    }

    companion object {
        private const val TAG = "StubProxyReceiver"
        const val EXTRA_TARGET_RECEIVER = "com.infinitecloner.stub.EXTRA_TARGET_RECEIVER"
    }
}

class StubProxyProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val file = resolveBackingFile(uri) ?: return null
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(cols, 1)
        val row = Array<Any?>(cols.size) { idx ->
            when (cols[idx]) {
                OpenableColumns.DISPLAY_NAME -> file.name
                OpenableColumns.SIZE -> file.length()
                else -> null
            }
        }
        cursor.addRow(row)
        return cursor
    }

    override fun getType(uri: Uri): String? {
        val file = resolveBackingFile(uri) ?: return "application/octet-stream"
        val ext = file.extension.lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val file = resolveBackingFile(uri)
            ?: throw FileNotFoundException("No backing file found for $uri")
        file.parentFile?.mkdirs()
        val pfdMode = ParcelFileDescriptor.parseMode(mode)
        return ParcelFileDescriptor.open(file, pfdMode)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    private fun resolveBackingFile(uri: Uri): File? {
        val encodedPath = uri.getQueryParameter(PARAM_FILE_PATH)
        if (!encodedPath.isNullOrBlank()) {
            val storageCtx = StubRuntimeSession.storagePolicyContext
            val resolved = if (storageCtx != null) {
                StubRuntime.resolveStoragePath(encodedPath, storageCtx).resolvedPath
            } else {
                encodedPath
            }
            return File(resolved)
        }

        // Fallback: resolve standard FileProvider path segments under clone private/external storage
        val ctx = context ?: return null
        val segments = uri.pathSegments
        if (segments.size < 2) return null
        val relPath = segments.drop(1).joinToString(File.separator)
        val candidates = listOfNotNull(
            File(ctx.filesDir, relPath),
            File(ctx.cacheDir, relPath),
            ctx.getExternalFilesDir(null)?.let { File(it, relPath) },
            ctx.externalCacheDir?.let { File(it, relPath) },
        )
        return candidates.firstOrNull { it.exists() } ?: candidates.firstOrNull()
    }

    companion object {
        private const val PARAM_FILE_PATH = "ic_path"

        fun rewriteOutgoingIntentUris(intent: Intent): Intent {
            val clonePkg = StubRuntimeSession.clonePackageName
            if (clonePkg.isEmpty()) return intent
            val owned = StubRuntimeSession.sourceOwnedAuthorities
            if (owned.isEmpty()) return intent

            val proxyAuthority = "$clonePkg.proxy"

            intent.data?.let { uri ->
                if (uri.scheme == "content" && uri.authority in owned) {
                    intent.setDataAndType(rewriteUri(uri, proxyAuthority), intent.type)
                }
            }

            if (intent.hasExtra(MediaStore.EXTRA_OUTPUT)) {
                @Suppress("DEPRECATION")
                val outUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(MediaStore.EXTRA_OUTPUT, Uri::class.java)
                } else {
                    intent.getParcelableExtra(MediaStore.EXTRA_OUTPUT)
                }
                if (outUri != null && outUri.scheme == "content" && outUri.authority in owned) {
                    intent.putExtra(MediaStore.EXTRA_OUTPUT, rewriteUri(outUri, proxyAuthority))
                }
            }

            val clip = intent.clipData
            if (clip != null) {
                var changed = false
                val items = mutableListOf<ClipData.Item>()
                for (i in 0 until clip.itemCount) {
                    val item = clip.getItemAt(i)
                    val u = item.uri
                    if (u != null && u.scheme == "content" && u.authority in owned) {
                        items += ClipData.Item(item.text, item.htmlText, item.intent, rewriteUri(u, proxyAuthority))
                        changed = true
                    } else {
                        items += item
                    }
                }
                if (changed && items.isNotEmpty()) {
                    val newClip = ClipData(clip.description, items.first())
                    for (i in 1 until items.size) newClip.addItem(items[i])
                    intent.clipData = newClip
                }
            }
            return intent
        }

        private fun rewriteUri(uri: Uri, proxyAuthority: String): Uri {
            return uri.buildUpon()
                .authority(proxyAuthority)
                .build()
        }
    }
}
