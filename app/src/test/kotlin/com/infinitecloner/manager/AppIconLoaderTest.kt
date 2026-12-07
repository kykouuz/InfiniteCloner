package com.infinitecloner.manager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.Executor

class AppIconLoaderTest {

    @Test
    fun cacheHitBindsSynchronouslyWithoutPlaceholderFlashOrBackgroundDecode() {
        val cache = AppIconLruCache<FakeBitmap>(maxWeight = 1_024) { it.weightKb }
        val iconA = FakeBitmap("icon-a-v1", weightKb = 64)
        var decodeCalls = 0
        val bgQueue = ManualQueueExecutor()
        val mainQueue = ManualQueueExecutor()

        val coordinator = AsyncIconCoordinator(
            cache = cache,
            decodeIcon = { pkg ->
                decodeCalls++
                if (pkg == "com.example.a") iconA else null
            },
            backgroundExecutor = bgQueue,
            mainDispatcher = mainQueue::execute,
        )

        val firstTarget = RecordingIconTarget()
        coordinator.bind(firstTarget, primaryPackageName = "com.example.a")
        assertEquals(1, firstTarget.placeholderCount)
        assertNull(firstTarget.displayedIcon)

        bgQueue.drainAll()
        mainQueue.drainAll()
        assertSame(iconA, firstTarget.displayedIcon)
        assertEquals(1, decodeCalls)

        // Second bind on another ViewHolder must hit memory cache synchronously without placeholder or background work
        val secondTarget = RecordingIconTarget()
        coordinator.bind(secondTarget, primaryPackageName = "com.example.a")
        assertEquals(0, secondTarget.placeholderCount)
        assertSame(iconA, secondTarget.displayedIcon)
        assertTrue(bgQueue.isEmpty())
        assertTrue(mainQueue.isEmpty())
        assertEquals(1, decodeCalls)
    }

    @Test
    fun recycledTargetDiscardsStaleBackgroundDecodeAndPreventsIconMismatch() {
        val cache = AppIconLruCache<FakeBitmap>(maxWeight = 1_024) { it.weightKb }
        val iconA = FakeBitmap("icon-a", weightKb = 64)
        val iconB = FakeBitmap("icon-b", weightKb = 64)
        val decodedPackages = mutableListOf<String>()
        val bgQueue = ManualQueueExecutor()
        val mainQueue = ManualQueueExecutor()

        val coordinator = AsyncIconCoordinator(
            cache = cache,
            decodeIcon = { pkg ->
                decodedPackages += pkg
                when (pkg) {
                    "com.example.a" -> iconA
                    "com.example.b" -> iconB
                    else -> null
                }
            },
            backgroundExecutor = bgQueue,
            mainDispatcher = mainQueue::execute,
        )

        // Simulate ViewHolder bound to A, then recycled to B before A's background task runs
        val recycledTarget = RecordingIconTarget()
        coordinator.bind(recycledTarget, primaryPackageName = "com.example.a")
        val taskA = bgQueue.popNext()!!

        coordinator.bind(recycledTarget, primaryPackageName = "com.example.b")
        val taskB = bgQueue.popNext()!!
        assertEquals(2, recycledTarget.placeholderCount)

        // Run taskA after target has already moved to B: must abort before decoding A
        taskA.run()
        assertTrue(decodedPackages.isEmpty())
        assertTrue(mainQueue.isEmpty())

        // Run taskB: decodes B and applies to target
        taskB.run()
        assertEquals(listOf("com.example.b"), decodedPackages)
        mainQueue.drainAll()
        assertSame(iconB, recycledTarget.displayedIcon)
        assertEquals(listOf(iconB), recycledTarget.shownIcons)

        // Now simulate race where taskA already finished decoding before target recycled to C,
        // and its main-thread callback arrives after rebind to C.
        val iconC = FakeBitmap("icon-c", weightKb = 64)
        val racingCoordinator = AsyncIconCoordinator(
            cache = AppIconLruCache(maxWeight = 1_024) { it.weightKb },
            decodeIcon = { pkg -> if (pkg == "com.example.a") iconA else iconC },
            backgroundExecutor = bgQueue,
            mainDispatcher = mainQueue::execute,
        )
        val target2 = RecordingIconTarget()
        racingCoordinator.bind(target2, "com.example.a")
        bgQueue.drainAll() // taskA decoded and posted callbackA to mainQueue

        racingCoordinator.bind(target2, "com.example.c")
        bgQueue.drainAll() // taskC decoded and posted callbackC to mainQueue
        mainQueue.drainAll()

        assertEquals(listOf(iconC), target2.shownIcons)
        assertSame(iconC, target2.displayedIcon)
    }

    @Test
    fun fallsBackToCloneIconWhenSourceIconMissingWithoutPoisoningMissingSourceKey() {
        val cache = AppIconLruCache<FakeBitmap>(maxWeight = 1_024) { it.weightKb }
        val cloneIcon = FakeBitmap("clone-s1-icon", weightKb = 64)
        val bgQueue = ManualQueueExecutor()
        val mainQueue = ManualQueueExecutor()

        val coordinator = AsyncIconCoordinator(
            cache = cache,
            decodeIcon = { pkg ->
                if (pkg == "com.infinitecloner.clone.missing.s1") cloneIcon else null
            },
            backgroundExecutor = bgQueue,
            mainDispatcher = mainQueue::execute,
        )

        val target = RecordingIconTarget()
        coordinator.bind(
            target = target,
            primaryPackageName = "com.missing.source",
            fallbackPackageName = "com.infinitecloner.clone.missing.s1",
        )
        bgQueue.drainAll()
        mainQueue.drainAll()

        assertSame(cloneIcon, target.displayedIcon)
        assertNull(cache.get("com.missing.source"))
        assertSame(cloneIcon, cache.get("com.infinitecloner.clone.missing.s1"))
    }

    @Test
    fun doesNotServeFallbackCloneIconFromCacheWhenPrimarySourceIconWasEvictedOrInvalidated() {
        val cache = AppIconLruCache<FakeBitmap>(maxWeight = 1_024) { it.weightKb }
        val updatedSourceIcon = FakeBitmap("updated-source", weightKb = 64)
        val badgedCloneIcon = FakeBitmap("badged-clone-s1", weightKb = 64)
        val bgQueue = ManualQueueExecutor()
        val mainQueue = ManualQueueExecutor()

        cache.put("com.infinitecloner.clone.via.s1", badgedCloneIcon)

        val coordinator = AsyncIconCoordinator(
            cache = cache,
            decodeIcon = { pkg ->
                when (pkg) {
                    "mark.via" -> updatedSourceIcon
                    "com.infinitecloner.clone.via.s1" -> badgedCloneIcon
                    else -> null
                }
            },
            backgroundExecutor = bgQueue,
            mainDispatcher = mainQueue::execute,
        )

        val headerTarget = RecordingIconTarget()
        coordinator.bind(
            target = headerTarget,
            primaryPackageName = "mark.via",
            fallbackPackageName = "com.infinitecloner.clone.via.s1",
        )

        // Must NOT synchronously bind the cached badged clone icon while source icon needs reloading
        assertNull(headerTarget.displayedIcon)
        assertEquals(1, headerTarget.placeholderCount)

        bgQueue.drainAll()
        mainQueue.drainAll()

        assertSame(updatedSourceIcon, headerTarget.displayedIcon)
        assertSame(updatedSourceIcon, cache.get("mark.via"))
    }

    @Test
    fun lruCacheEvictsLeastRecentlyUsedEntriesWithinWeightBudget() {
        val cache = AppIconLruCache<FakeBitmap>(maxWeight = 100) { it.weightKb }
        val iconA = FakeBitmap("a", weightKb = 40)
        val iconB = FakeBitmap("b", weightKb = 40)
        val iconC = FakeBitmap("c", weightKb = 40)

        cache.put("a", iconA)
        cache.put("b", iconB)
        assertSame(iconA, cache.get("a")) // touch A so B is LRU

        cache.put("c", iconC)
        assertSame(iconA, cache.get("a"))
        assertNull(cache.get("b"))
        assertSame(iconC, cache.get("c"))
        assertEquals(80, cache.currentWeight())
    }

    @Test
    fun invalidatesCachedIconOnPackageChangeActionsAndReloadsUpdatedIcon() {
        val cache = AppIconLruCache<FakeBitmap>(maxWeight = 1_024) { it.weightKb }
        var version = 1
        val iconV1 = FakeBitmap("v1", weightKb = 64)
        val iconV2 = FakeBitmap("v2", weightKb = 64)
        val bgQueue = ManualQueueExecutor()
        val mainQueue = ManualQueueExecutor()

        val coordinator = AsyncIconCoordinator(
            cache = cache,
            decodeIcon = { pkg ->
                if (pkg == "mark.via") {
                    if (version == 1) iconV1 else iconV2
                } else {
                    null
                }
            },
            backgroundExecutor = bgQueue,
            mainDispatcher = mainQueue::execute,
        )

        val target = RecordingIconTarget()
        coordinator.bind(target, "mark.via")
        bgQueue.drainAll()
        mainQueue.drainAll()
        assertSame(iconV1, target.displayedIcon)

        // Unrelated action does not invalidate cache
        PackageIconInvalidator.onPackageBroadcast(
            action = "android.intent.action.SCREEN_ON",
            packageName = "mark.via",
            invalidate = coordinator::invalidatePackage,
        )
        assertSame(iconV1, cache.get("mark.via"))

        // Package replacement invalidates cache and subsequent bind loads v2 without placeholder flicker on same target
        val beforeInvalidateRevision = coordinator.revision()
        version = 2
        val invalidated = PackageIconInvalidator.onPackageBroadcast(
            action = "android.intent.action.PACKAGE_REPLACED",
            packageName = "mark.via",
            invalidate = coordinator::invalidatePackage,
        )
        assertTrue(invalidated)
        assertTrue(coordinator.revision() > beforeInvalidateRevision)
        assertNull(cache.get("mark.via"))

        coordinator.bind(target, "mark.via")
        assertEquals(1, target.placeholderCount) // same package key keeps old icon while refreshing
        bgQueue.drainAll()
        mainQueue.drainAll()
        assertSame(iconV2, target.displayedIcon)
    }

    private data class FakeBitmap(val label: String, val weightKb: Int)

    private class RecordingIconTarget : IconBindTarget<FakeBitmap> {
        override var bindState: IconBindState? = null
        var placeholderCount: Int = 0
        var displayedIcon: FakeBitmap? = null
        val shownIcons = mutableListOf<FakeBitmap>()

        override fun showPlaceholder() {
            placeholderCount++
            displayedIcon = null
        }

        override fun showIcon(icon: FakeBitmap) {
            displayedIcon = icon
            shownIcons += icon
        }
    }

    private class ManualQueueExecutor : Executor {
        private val queue = ArrayDeque<Runnable>()

        override fun execute(command: Runnable) {
            queue.addLast(command)
        }

        fun popNext(): Runnable? = if (queue.isEmpty()) null else queue.removeFirst()

        fun isEmpty(): Boolean = queue.isEmpty()

        fun drainAll() {
            while (queue.isNotEmpty()) {
                queue.removeFirst().run()
            }
        }
    }
}
