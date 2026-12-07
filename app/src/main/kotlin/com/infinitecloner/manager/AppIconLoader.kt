package com.infinitecloner.manager

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.widget.ImageView
import java.lang.ref.WeakReference
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe weight-bounded LRU cache for decoded application icons.
 */
internal class AppIconLruCache<V : Any>(
    private val maxWeight: Int,
    private val weightOf: (V) -> Int,
) {
    init {
        require(maxWeight > 0) { "maxWeight must be > 0, got $maxWeight" }
    }

    private val lock = Any()
    private var totalWeight: Int = 0
    private val map = LinkedHashMap<String, V>(16, 0.75f, true)

    fun get(key: String): V? = synchronized(lock) {
        map[key]
    }

    fun put(key: String, value: V): V? {
        val entryWeight = weightOf(value).coerceAtLeast(1)
        synchronized(lock) {
            val previous = map.remove(key)
            if (previous != null) {
                totalWeight -= safeWeight(previous)
            }
            if (entryWeight > maxWeight) {
                return previous
            }
            map[key] = value
            totalWeight += entryWeight
            trimToSizeLocked()
            return previous
        }
    }

    fun remove(key: String): V? = synchronized(lock) {
        val removed = map.remove(key)
        if (removed != null) {
            totalWeight -= safeWeight(removed)
        }
        removed
    }

    fun clear() = synchronized(lock) {
        map.clear()
        totalWeight = 0
    }

    fun currentWeight(): Int = synchronized(lock) { totalWeight }

    private fun safeWeight(value: V): Int = weightOf(value).coerceAtLeast(1)

    private fun trimToSizeLocked() {
        val iterator = map.entries.iterator()
        while (totalWeight > maxWeight && iterator.hasNext()) {
            val eldest = iterator.next()
            totalWeight -= safeWeight(eldest.value)
            iterator.remove()
        }
    }
}

internal class IconBindState {
    val token = AtomicLong(0L)

    @Volatile
    var requestKey: String? = null
}

internal interface IconBindTarget<V : Any> {
    var bindState: IconBindState?
    fun showPlaceholder()
    fun showIcon(icon: V)
}

/**
 * Coordinates synchronous LRU memory hits and off-thread icon decoding with token-guarded binding
 * so fast RecyclerView scrolling avoids main-thread stalls, flicker, and recycled-view mismatch.
 */
internal class AsyncIconCoordinator<V : Any>(
    private val cache: AppIconLruCache<V>,
    private val decodeIcon: (packageName: String) -> V?,
    private val backgroundExecutor: Executor,
    private val mainDispatcher: (Runnable) -> Unit,
) {
    private val tokenSeq = AtomicLong(0L)

    fun bind(
        target: IconBindTarget<V>,
        primaryPackageName: String,
        fallbackPackageName: String? = null,
    ) {
        val requestKey = if (fallbackPackageName != null) {
            "$primaryPackageName|$fallbackPackageName"
        } else {
            primaryPackageName
        }
        val state = target.bindState ?: IconBindState().also { target.bindState = it }
        val prevKey = state.requestKey
        val token = tokenSeq.incrementAndGet()
        state.token.set(token)
        state.requestKey = requestKey

        val cached = cache.get(primaryPackageName)
            ?: fallbackPackageName?.let { cache.get(it) }
        if (cached != null) {
            target.showIcon(cached)
            return
        }

        if (prevKey != requestKey) {
            target.showPlaceholder()
        }

        val targetRef = WeakReference(target)
        backgroundExecutor.execute {
            if (state.token.get() != token || targetRef.get() == null) return@execute

            val loaded = loadOrGetCached(primaryPackageName)
                ?: fallbackPackageName?.let { loadOrGetCached(it) }
                ?: return@execute

            if (state.token.get() != token || targetRef.get() == null) return@execute

            mainDispatcher(
                Runnable {
                    val boundTarget = targetRef.get() ?: return@Runnable
                    if (state.token.get() == token) {
                        boundTarget.showIcon(loaded)
                    }
                },
            )
        }
    }

    fun cancel(target: IconBindTarget<V>) {
        target.bindState?.let { state ->
            state.token.incrementAndGet()
            state.requestKey = null
        }
    }

    fun invalidatePackage(packageName: String) {
        if (packageName.isNotBlank()) {
            cache.remove(packageName)
        }
    }

    fun clearCache() {
        cache.clear()
    }

    private fun loadOrGetCached(packageName: String): V? {
        cache.get(packageName)?.let { return it }
        val decoded = runCatching { decodeIcon(packageName) }.getOrNull() ?: return null
        cache.put(packageName, decoded)
        return decoded
    }
}

internal object PackageIconInvalidator {
    private val INVALIDATING_ACTIONS = setOf(
        Intent.ACTION_PACKAGE_ADDED,
        Intent.ACTION_PACKAGE_REPLACED,
        Intent.ACTION_PACKAGE_REMOVED,
        Intent.ACTION_PACKAGE_FULLY_REMOVED,
        Intent.ACTION_PACKAGE_CHANGED,
    )

    fun onPackageBroadcast(
        action: String?,
        packageName: String?,
        invalidate: (String) -> Unit,
    ) {
        if (action in INVALIDATING_ACTIONS && !packageName.isNullOrBlank()) {
            invalidate(packageName)
        }
    }
}

internal class AndroidAppIconLoader(
    context: Context,
    private val packageManager: PackageManager = context.packageManager,
) {
    private val maxIconSizePx = (context.resources.displayMetrics.density * 48f).toInt().coerceIn(96, 192)
    private val cacheMaxKb = (Runtime.getRuntime().maxMemory() / 1024L / 8L).toInt().coerceIn(4 * 1024, 16 * 1024)
    private val cache = AppIconLruCache<Bitmap>(maxWeight = cacheMaxKb) { bitmap ->
        (bitmap.allocationByteCount / 1024).coerceAtLeast(1)
    }

    private val threadCounter = AtomicInteger(0)
    private val executor = Executors.newFixedThreadPool(WORKER_THREAD_COUNT) { runnable ->
        Thread(runnable, "ic-icon-${threadCounter.incrementAndGet()}").apply {
            isDaemon = true
        }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var isShutDown = false

    private val coordinator = AsyncIconCoordinator(
        cache = cache,
        decodeIcon = { pkg -> decodePackageBitmap(pkg) },
        backgroundExecutor = executor,
        mainDispatcher = { runnable ->
            if (!isShutDown) {
                mainHandler.post {
                    if (!isShutDown) {
                        runnable.run()
                    }
                }
            }
        },
    )

    fun bind(
        imageView: ImageView,
        primaryPackageName: String,
        fallbackPackageName: String? = null,
    ) {
        if (isShutDown) return
        val target = obtainTarget(imageView)
        coordinator.bind(
            target = target,
            primaryPackageName = primaryPackageName,
            fallbackPackageName = fallbackPackageName,
        )
    }

    fun cancel(imageView: ImageView) {
        val target = imageView.getTag(R.id.tag_icon_bind_target) as? ImageViewIconTarget ?: return
        coordinator.cancel(target)
    }

    fun invalidatePackage(packageName: String) {
        coordinator.invalidatePackage(packageName)
    }

    fun shutdown() {
        isShutDown = true
        mainHandler.removeCallbacksAndMessages(null)
        executor.shutdownNow()
        coordinator.clearCache()
    }

    private fun obtainTarget(imageView: ImageView): ImageViewIconTarget {
        val existing = imageView.getTag(R.id.tag_icon_bind_target) as? ImageViewIconTarget
        if (existing != null) return existing
        return ImageViewIconTarget(imageView).also {
            imageView.setTag(R.id.tag_icon_bind_target, it)
        }
    }

    private fun decodePackageBitmap(packageName: String): Bitmap? {
        val drawable = runCatching { packageManager.getApplicationIcon(packageName) }.getOrNull() ?: return null
        val rawW = drawable.intrinsicWidth
        val rawH = drawable.intrinsicHeight
        val (width, height) = if (rawW > 0 && rawH > 0) {
            if (rawW <= maxIconSizePx && rawH <= maxIconSizePx) {
                rawW to rawH
            } else {
                val scale = maxIconSizePx.toFloat() / maxOf(rawW, rawH).toFloat()
                (rawW * scale).toInt().coerceAtLeast(1) to (rawH * scale).toInt().coerceAtLeast(1)
            }
        } else {
            maxIconSizePx to maxIconSizePx
        }
        return runCatching {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, width, height)
            drawable.draw(canvas)
            bitmap
        }.getOrNull()
    }

    private class ImageViewIconTarget(
        private val imageView: ImageView,
    ) : IconBindTarget<Bitmap> {
        override var bindState: IconBindState? = null

        override fun showPlaceholder() {
            imageView.setImageResource(R.drawable.bg_app_icon_placeholder)
        }

        override fun showIcon(icon: Bitmap) {
            imageView.setImageBitmap(icon)
        }
    }

    companion object {
        private const val WORKER_THREAD_COUNT = 3
    }
}
