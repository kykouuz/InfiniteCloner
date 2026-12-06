package com.infinitecloner.core.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StubRuntimeTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun returnsChineseRecoveryGuideWithoutCrashingWhenSourceAppIsMissing() {
        val privateDir = tempFolder.newFolder("clone_private_missing")
        val seedJson = """
            {"seedVersion":1,"targetPackageName":"mark.via","sourceDisplayName":"Via","clonePackageName":"com.infinitecloner.clone.mark_via_a1b2c3d4.s1","cloneDisplayName":"Via #1","slotNumber":1,"sourceVersionCode":20251024,"createdAtEpochMs":1733460000000}
        """.trimIndent()

        val decision = StubRuntime.bootstrap(
            seedJson = seedJson,
            privateStorageDir = privateDir,
            sourceAppProbe = { null },
        )

        assertTrue("Expected ShowRecoveryGuide, got $decision", decision is BootstrapDecision.ShowRecoveryGuide)
        val guide = decision as BootstrapDecision.ShowRecoveryGuide
        assertEquals("mark.via", guide.targetPackageName)
        assertEquals("Via", guide.sourceDisplayName)
        assertEquals(1, guide.slotNumber)
        assertTrue("Guide must tell user to reinstall source app", guide.message.contains("重新安装"))
        assertTrue("Guide must reassure user that local data is preserved", guide.message.contains("数据"))
    }

    @Test
    fun launchesSourceAppAutonomouslyAndPersistsSeedInClonePrivateStorage() {
        val privateDir = tempFolder.newFolder("clone_private_ok")
        val seedJson = """
            {"seedVersion":1,"targetPackageName":"mark.via","sourceDisplayName":"Via","clonePackageName":"com.infinitecloner.clone.mark_via_a1b2c3d4.s1","cloneDisplayName":"Via #1","slotNumber":1,"sourceVersionCode":20251024,"createdAtEpochMs":1733460000000}
        """.trimIndent()

        val sourceInfo = SourceAppRuntimeInfo(
            packageName = "mark.via",
            versionCode = 20251024L,
            baseApkPath = "/data/app/mark.via/base.apk",
            launcherActivityName = "mark.via.Shell",
        )

        val firstDecision = StubRuntime.bootstrap(
            seedJson = seedJson,
            privateStorageDir = privateDir,
            sourceAppProbe = { pkg -> if (pkg == "mark.via") sourceInfo else null },
        )
        assertTrue(firstDecision is BootstrapDecision.LaunchSourceApp)
        val launch = firstDecision as BootstrapDecision.LaunchSourceApp
        assertEquals("mark.via", launch.sourceInfo.packageName)
        assertEquals("mark.via.Shell", launch.sourceInfo.launcherActivityName)

        // Subsequent launch can even recover autonomously from private storage if asset seed is null
        val secondDecision = StubRuntime.bootstrap(
            seedJson = null,
            privateStorageDir = privateDir,
            sourceAppProbe = { pkg -> if (pkg == "mark.via") sourceInfo else null },
        )
        assertTrue(secondDecision is BootstrapDecision.LaunchSourceApp)
        assertEquals(1, (secondDecision as BootstrapDecision.LaunchSourceApp).seed.slotNumber)
    }

    @Test
    fun recordsSanitizedCrashSummaryToPrivateStorageWithoutLeakingSecretsOrPii() {
        val privateDir = tempFolder.newFolder("clone_private_crash")
        val sensitiveError = IllegalStateException(
            "Startup failed for user 13812345678 email=alice@example.com " +
                "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTYifQ.signature12345 " +
                "token=superSecretToken999 password=myPass!23 oaid=abcd1234ef567890abcd1234ef567890",
        )

        val record = StubRuntime.recordCrash(
            privateStorageDir = privateDir,
            threadName = "main",
            throwable = sensitiveError,
            clonePackageName = "com.infinitecloner.clone.mark_via_a1b2c3d4.s1",
            targetPackageName = "mark.via",
        )

        assertTrue("Crash file must be written inside clone private storage", record.logFile.isFile)
        assertTrue(record.logFile.canonicalPath.startsWith(privateDir.canonicalPath))

        val persisted = StubRuntime.readLatestCrashSummary(privateDir)
        assertNotNull(persisted)
        assertEquals(record.sanitizedSummary, persisted)

        assertTrue(persisted!!.contains("IllegalStateException"))
        assertTrue(persisted.contains("mark.via"))
        assertFalse("Must redact phone number", persisted.contains("13812345678"))
        assertFalse("Must redact email", persisted.contains("alice@example.com"))
        assertFalse("Must redact bearer/JWT token", persisted.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertFalse("Must redact token value", persisted.contains("superSecretToken999"))
        assertFalse("Must redact password value", persisted.contains("myPass!23"))
        assertFalse("Must redact OAID value", persisted.contains("abcd1234ef567890abcd1234ef567890"))
    }

    @Test
    fun redirectsInternalAndExternalAppPrivateStorageWhileKeepingSourceApkAndPublicGalleryPassthrough() {
        val ctx = CloneStoragePolicyContext(
            sourcePackageName = "cn.ulearning.yxy",
            clonePackageName = "com.infinitecloner.clone.cn_ulearning_yxy_12345678.s1",
            userId = 0,
        )

        // Internal private storage variants must redirect to clone's own directory
        val internalCases = mapOf(
            "/data/data/cn.ulearning.yxy" to "/data/data/${ctx.clonePackageName}",
            "/data/data/cn.ulearning.yxy/files/ijm/libexec.so" to "/data/data/${ctx.clonePackageName}/files/ijm/libexec.so",
            "/data/user/0/cn.ulearning.yxy/shared_prefs/login.xml" to "/data/user/0/${ctx.clonePackageName}/shared_prefs/login.xml",
            "/data/user_de/0/cn.ulearning.yxy/databases/session.db" to "/data/user_de/0/${ctx.clonePackageName}/databases/session.db",
            "/data/user/0//cn.ulearning.yxy/cache/../files/token.dat" to "/data/user/0/${ctx.clonePackageName}/files/token.dat",
        )
        for ((input, expected) in internalCases) {
            val resolved = StubRuntime.resolveStoragePath(input, ctx)
            assertEquals("Failed redirecting internal path $input", expected, resolved.resolvedPath)
            assertEquals(PathAccessMode.ISOLATED_REDIRECT, resolved.mode)
            assertTrue(resolved.wasRedirected)
        }

        // External app-specific storage variants must redirect to clone's own external directory
        val externalCases = mapOf(
            "/sdcard/Android/data/cn.ulearning.yxy/files/amap/cache.dat" to "/sdcard/Android/data/${ctx.clonePackageName}/files/amap/cache.dat",
            "/storage/emulated/0/Android/data/cn.ulearning.yxy/cache/img.jpg" to "/storage/emulated/0/${ctx.clonePackageName.let { "Android/data/$it" }}/cache/img.jpg",
            "/storage/self/primary/Android/data/cn.ulearning.yxy/files/doc.pdf" to "/storage/self/primary/Android/data/${ctx.clonePackageName}/files/doc.pdf",
            "/storage/emulated/0/Android/obb/cn.ulearning.yxy/main.obb" to "/storage/emulated/0/Android/obb/${ctx.clonePackageName}/main.obb",
            "/storage/emulated/0/Android/media/cn.ulearning.yxy/voice.m4a" to "/storage/emulated/0/Android/media/${ctx.clonePackageName}/voice.m4a",
        )
        for ((input, expected) in externalCases) {
            val resolved = StubRuntime.resolveStoragePath(input, ctx)
            assertEquals("Failed redirecting external path $input", expected, resolved.resolvedPath)
            assertEquals(PathAccessMode.ISOLATED_REDIRECT, resolved.mode)
        }

        // Genuine unmodified source APK & native libs must pass through read-only untouched
        val sourceApkPaths = listOf(
            "/data/app/~~5R3Z32l8IOPDrordXiqJsA==/cn.ulearning.yxy-d-n3J0PY9S0HzrC2v-Ve2A==/base.apk",
            "/data/app/~~5R3Z32l8IOPDrordXiqJsA==/cn.ulearning.yxy-d-n3J0PY9S0HzrC2v-Ve2A==/lib/arm64/liblocSDK8b.so",
        )
        for (apkPath in sourceApkPaths) {
            val resolved = StubRuntime.resolveStoragePath(apkPath, ctx)
            assertEquals(apkPath, resolved.resolvedPath)
            assertEquals(PathAccessMode.READ_ONLY_PASSTHROUGH, resolved.mode)
            assertFalse(resolved.wasRedirected)
        }

        // Public gallery & shared storage must pass through untouched
        val publicPaths = listOf(
            "/sdcard/DCIM/Camera/IMG_20261206.jpg",
            "/storage/emulated/0/Pictures/Screenshots/hw.png",
            "/storage/emulated/0/Download/report.pdf",
        )
        for (publicPath in publicPaths) {
            val resolved = StubRuntime.resolveStoragePath(publicPath, ctx)
            assertEquals(publicPath, resolved.resolvedPath)
            assertEquals(PathAccessMode.SHARED_PASSTHROUGH, resolved.mode)
            assertFalse(resolved.wasRedirected)
        }

        // Prefix-collision package names must NOT be rewritten
        val siblingPkgPath = "/data/user/0/cn.ulearning.yxy.debug/files/a.txt"
        val siblingResolved = StubRuntime.resolveStoragePath(siblingPkgPath, ctx)
        assertEquals(siblingPkgPath, siblingResolved.resolvedPath)
        assertFalse(siblingResolved.wasRedirected)

        // Clone's own already-isolated paths are idempotent
        val ownPath = "/data/user/0/${ctx.clonePackageName}/files/local.db"
        val ownResolved = StubRuntime.resolveStoragePath(ownPath, ctx)
        assertEquals(ownPath, ownResolved.resolvedPath)
        assertEquals(PathAccessMode.ALREADY_ISOLATED, ownResolved.mode)
        assertFalse(ownResolved.wasRedirected)

        // Native redirect rules must include both internal and external prefixes for arm64-v8a hook
        val nativeRules = StubRuntime.nativeRedirectRules(ctx)
        assertTrue(nativeRules.any { it.sourcePrefix == "/data/data/cn.ulearning.yxy" && it.targetPrefix == "/data/data/${ctx.clonePackageName}" })
        assertTrue(nativeRules.any { it.sourcePrefix == "/data/user/0/cn.ulearning.yxy" && it.targetPrefix == "/data/user/0/${ctx.clonePackageName}" })
        assertTrue(nativeRules.any { it.sourcePrefix == "/storage/emulated/0/Android/data/cn.ulearning.yxy" && it.targetPrefix == "/storage/emulated/0/Android/data/${ctx.clonePackageName}" })
        assertTrue(nativeRules.any { it.sourcePrefix == "/sdcard/Android/data/cn.ulearning.yxy" && it.targetPrefix == "/sdcard/Android/data/${ctx.clonePackageName}" })
    }

    @Test
    fun enforcesDualFaceIdentitySpoofingForInternalAppQueriesAndAndroid15SystemServiceCalls() {
        val identity = CloneIdentityContext(
            sourcePackageName = "cn.ulearning.yxy",
            clonePackageName = "com.infinitecloner.clone.cn_ulearning_yxy_12345678.s2",
            cloneUid = 10542,
        )

        // Internal view: both source and clone package queries return genuine source package + official signatures
        val selfQuery = StubRuntime.resolvePackageInfoQuery("cn.ulearning.yxy", identity)
        assertTrue(selfQuery is PackageQueryResolution.SpoofAsSource)
        val selfSpoof = selfQuery as PackageQueryResolution.SpoofAsSource
        assertEquals("cn.ulearning.yxy", selfSpoof.queryTargetPackage)
        assertEquals("cn.ulearning.yxy", selfSpoof.visiblePackageName)
        assertTrue(selfSpoof.spoofSignaturesAndSigningInfo)
        assertTrue(selfSpoof.preserveIsolatedDataDirs)

        val clonePkgQuery = StubRuntime.resolvePackageInfoQuery(identity.clonePackageName, identity)
        assertTrue(clonePkgQuery is PackageQueryResolution.SpoofAsSource)
        assertEquals("cn.ulearning.yxy", (clonePkgQuery as PackageQueryResolution.SpoofAsSource).visiblePackageName)

        val thirdPartyQuery = StubRuntime.resolvePackageInfoQuery("com.android.providers.media", identity)
        assertEquals(PackageQueryResolution.PassThrough, thirdPartyQuery)

        // External Android 15 system service IPC view: rewrite caller package to real clone package
        assertEquals(
            identity.clonePackageName,
            StubRuntime.resolveSystemServiceCallerPackage(
                serviceInterface = "android.app.INotificationManager",
                methodName = "enqueueNotificationWithTag",
                passedPackageName = "cn.ulearning.yxy",
                context = identity,
            ),
        )
        assertEquals(
            identity.clonePackageName,
            StubRuntime.resolveSystemServiceCallerPackage(
                serviceInterface = "android.location.ILocationManager",
                methodName = "registerLocationListener",
                passedPackageName = "cn.ulearning.yxy",
                context = identity,
            ),
        )
        assertEquals(
            identity.clonePackageName,
            StubRuntime.resolveSystemServiceCallerPackage(
                serviceInterface = "com.android.internal.app.IAppOpsService",
                methodName = "noteOperation",
                passedPackageName = "cn.ulearning.yxy",
                context = identity,
            ),
        )
        assertEquals(
            identity.clonePackageName,
            StubRuntime.resolveSystemServiceCallerPackage(
                serviceInterface = "android.content.pm.IPackageManager",
                methodName = "checkPermission",
                passedPackageName = "cn.ulearning.yxy",
                context = identity,
            ),
        )
        // PackageInfo & signature queries on IPackageManager map clone pkg -> genuine source pkg so official certs are returned
        assertEquals(
            "cn.ulearning.yxy",
            StubRuntime.resolveSystemServiceCallerPackage(
                serviceInterface = "android.content.pm.IPackageManager",
                methodName = "getPackageInfoVersioned",
                passedPackageName = identity.clonePackageName,
                context = identity,
            ),
        )
        assertEquals(
            "cn.ulearning.yxy",
            StubRuntime.resolveSystemServiceCallerPackage(
                serviceInterface = "android.content.pm.IPackageManager",
                methodName = "checkSignatures",
                passedPackageName = "cn.ulearning.yxy",
                context = identity,
            ),
        )
        // Unrelated packages remain untouched
        assertEquals(
            "com.android.camera",
            StubRuntime.resolveSystemServiceCallerPackage(
                serviceInterface = "android.app.IActivityTaskManager",
                methodName = "startActivity",
                passedPackageName = "com.android.camera",
                context = identity,
            ),
        )

        // Android 15 AttributionSource chain aligns clone UID entries to clonePackageName
        val chain = listOf(
            AttributionSourceEntry(uid = 10542, packageName = "cn.ulearning.yxy", attributionTag = "amap_loc"),
            AttributionSourceEntry(uid = 1000, packageName = "android", attributionTag = null),
            AttributionSourceEntry(uid = 10542, packageName = null, attributionTag = "camera_face"),
        )
        val resolvedChain = StubRuntime.resolveAttributionChain(chain, identity)
        assertEquals(identity.clonePackageName, resolvedChain[0].packageName)
        assertEquals("amap_loc", resolvedChain[0].attributionTag)
        assertEquals("android", resolvedChain[1].packageName)
        assertEquals(identity.clonePackageName, resolvedChain[2].packageName)
        assertEquals("camera_face", resolvedChain[2].attributionTag)

        // Provider authority resolution: source-owned authorities map to clone; public gallery/SAF pass through
        val sourceOwnedAuthorities = setOf("cn.ulearning.yxy.fileprovider", "cn.ulearning.yxy.uikit.fileprovider")
        assertEquals(
            "${identity.clonePackageName}.fileprovider",
            StubRuntime.resolveProviderAuthority("cn.ulearning.yxy.fileprovider", sourceOwnedAuthorities, identity),
        )
        assertEquals(
            "media",
            StubRuntime.resolveProviderAuthority("media", sourceOwnedAuthorities, identity),
        )
        assertEquals(
            "com.android.providers.media.documents",
            StubRuntime.resolveProviderAuthority("com.android.providers.media.documents", sourceOwnedAuthorities, identity),
        )
    }
}
