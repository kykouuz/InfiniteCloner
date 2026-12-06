package com.infinitecloner.core.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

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

    @Test
    fun persistsVirtualDeviceProfileAutonomouslyAcrossColdStartsAndRotatesOnlyOnNewerSeedVersion() {
        val slot1Dir = tempFolder.newFolder("slot1_private")
        val slot2Dir = tempFolder.newFolder("slot2_private")
        val sourceInfo = SourceAppRuntimeInfo(
            packageName = "com.zjwh.android_wh_physicalfitness",
            versionCode = 401L,
            baseApkPath = "/data/app/sport/base.apk",
            launcherActivityName = "com.zjwh.android_wh_physicalfitness.mvi.splash.SplashActivity",
        )

        val profile1 = StubRuntime.generateVirtualDeviceProfile()
        val profile2 = StubRuntime.generateVirtualDeviceProfile()
        assertFalse("Generated profiles must be distinct", profile1.androidId == profile2.androidId)
        assertFalse("Generated OAIDs must be distinct", profile1.oaid == profile2.oaid)

        val seed1Json = CloneSeedCodec.encode(
            CloneSeed(
                seedVersion = 1,
                targetPackageName = sourceInfo.packageName,
                sourceDisplayName = "运动世界",
                clonePackageName = "com.infinitecloner.clone.sport.s1",
                cloneDisplayName = "运动世界 #1",
                slotNumber = 1,
                sourceVersionCode = 401L,
                createdAtEpochMs = 1733460000000L,
                virtualDeviceProfile = profile1,
            ),
        )
        val seed2Json = CloneSeedCodec.encode(
            CloneSeed(
                seedVersion = 1,
                targetPackageName = sourceInfo.packageName,
                sourceDisplayName = "运动世界",
                clonePackageName = "com.infinitecloner.clone.sport.s2",
                cloneDisplayName = "运动世界 #2",
                slotNumber = 2,
                sourceVersionCode = 401L,
                createdAtEpochMs = 1733460001000L,
                virtualDeviceProfile = profile2,
            ),
        )

        val slot1Boot1 = StubRuntime.bootstrap(seed1Json, slot1Dir) { sourceInfo } as BootstrapDecision.LaunchSourceApp
        val slot1Boot2 = StubRuntime.bootstrap(seed1Json, slot1Dir) { sourceInfo } as BootstrapDecision.LaunchSourceApp
        val slot1Boot3NoAsset = StubRuntime.bootstrap(null, slot1Dir) { sourceInfo } as BootstrapDecision.LaunchSourceApp
        val slot2Boot1 = StubRuntime.bootstrap(seed2Json, slot2Dir) { sourceInfo } as BootstrapDecision.LaunchSourceApp

        // Same clone keeps constant ANDROID_ID / OAID across repeated cold starts
        assertEquals(profile1, slot1Boot1.seed.virtualDeviceProfile)
        assertEquals(profile1, slot1Boot2.seed.virtualDeviceProfile)
        assertEquals(profile1, slot1Boot3NoAsset.seed.virtualDeviceProfile)

        // Different clone slots stay strictly isolated
        assertEquals(profile2, slot2Boot1.seed.virtualDeviceProfile)
        assertFalse(slot1Boot1.seed.virtualDeviceProfile!!.androidId == slot2Boot1.seed.virtualDeviceProfile!!.androidId)
        assertFalse(slot1Boot1.seed.virtualDeviceProfile!!.oaid == slot2Boot1.seed.virtualDeviceProfile!!.oaid)

        // Legacy seed without virtualDeviceProfile auto-generates once and stays stable across restarts
        val legacyDir = tempFolder.newFolder("legacy_private")
        val legacySeedJson = """
            {"seedVersion":1,"targetPackageName":"com.zjwh.android_wh_physicalfitness","sourceDisplayName":"运动世界","clonePackageName":"com.infinitecloner.clone.sport.s3","cloneDisplayName":"运动世界 #3","slotNumber":3,"sourceVersionCode":401,"createdAtEpochMs":1733460002000}
        """.trimIndent()
        val legacyBoot1 = StubRuntime.bootstrap(legacySeedJson, legacyDir) { sourceInfo } as BootstrapDecision.LaunchSourceApp
        val legacyBoot2 = StubRuntime.bootstrap(legacySeedJson, legacyDir) { sourceInfo } as BootstrapDecision.LaunchSourceApp
        assertNotNull(legacyBoot1.seed.virtualDeviceProfile)
        assertEquals(legacyBoot1.seed.virtualDeviceProfile, legacyBoot2.seed.virtualDeviceProfile)

        // Newer seedVersion (e.g. device-reset / 换机重置) rotates the persisted profile
        val rotatedProfile = StubRuntime.generateVirtualDeviceProfile()
        val rotatedSeedJson = CloneSeedCodec.encode(
            slot1Boot1.seed.copy(seedVersion = 2, virtualDeviceProfile = rotatedProfile),
        )
        val rotatedBoot = StubRuntime.bootstrap(rotatedSeedJson, slot1Dir) { sourceInfo } as BootstrapDecision.LaunchSourceApp
        assertEquals(rotatedProfile, rotatedBoot.seed.virtualDeviceProfile)
        assertFalse(profile1.oaid == rotatedBoot.seed.virtualDeviceProfile!!.oaid)
    }

    @Test
    fun preservesLocalDataOnLosslessUpgradeAndSelfWipesOnlyOnceOnDeviceResetSeed() {
        val slot1FilesDir = tempFolder.newFolder("reset_slot1_files")
        val slot1PrefsDir = tempFolder.newFolder("reset_slot1_shared_prefs")
        val slot1DbDir = tempFolder.newFolder("reset_slot1_databases")
        val slot1ExtDir = tempFolder.newFolder("reset_slot1_external")
        val slot2FilesDir = tempFolder.newFolder("reset_slot2_files")

        val sourceInfoV1 = SourceAppRuntimeInfo(
            packageName = "cn.ulearning.yxy",
            versionCode = 100L,
            baseApkPath = "/data/app/ulearning/base.apk",
            launcherActivityName = "cn.ulearning.yxy.MainActivity",
        )
        val sourceInfoV2 = sourceInfoV1.copy(versionCode = 200L)

        val profile1 = StubRuntime.generateVirtualDeviceProfile()
        val profile2 = StubRuntime.generateVirtualDeviceProfile()

        val initialSeed1 = CloneSeed(
            seedVersion = 1,
            targetPackageName = "cn.ulearning.yxy",
            sourceDisplayName = "优学院",
            clonePackageName = "com.infinitecloner.clone.cn_ulearning_yxy_12345678.s1",
            cloneDisplayName = "优学院 #1",
            slotNumber = 1,
            sourceVersionCode = 100L,
            createdAtEpochMs = 1733460000000L,
            virtualDeviceProfile = profile1,
        )
        val initialSeed2 = initialSeed1.copy(
            clonePackageName = "com.infinitecloner.clone.cn_ulearning_yxy_12345678.s2",
            cloneDisplayName = "优学院 #2",
            slotNumber = 2,
            virtualDeviceProfile = profile2,
        )

        // Initial launch of slot #1 and sibling slot #2
        val boot1 = StubRuntime.bootstrap(
            seedJson = CloneSeedCodec.encode(initialSeed1),
            privateStorageDir = slot1FilesDir,
            sourceAppProbe = { sourceInfoV1 },
            additionalDataDirsToWipe = listOf(slot1PrefsDir, slot1DbDir, slot1ExtDir),
        ) as BootstrapDecision.LaunchSourceApp
        assertFalse(boot1.performedSelfWipe)
        assertEquals(profile1, boot1.virtualDeviceProfile)

        StubRuntime.bootstrap(
            seedJson = CloneSeedCodec.encode(initialSeed2),
            privateStorageDir = slot2FilesDir,
            sourceAppProbe = { sourceInfoV1 },
        )

        // Simulate logged-in user data in slot #1 and sibling slot #2
        val slot1TokenFile = File(slot1FilesDir, "session/token.dat").apply {
            parentFile.mkdirs()
            writeText("slot1-auth-token")
        }
        val slot1PrefsFile = File(slot1PrefsDir, "login.xml").apply { writeText("<map>slot1</map>") }
        val slot1DbFile = File(slot1DbDir, "user.db").apply { writeText("sqlite-slot1") }
        val slot1ExtFile = File(slot1ExtDir, "files/cache.bin").apply {
            parentFile.mkdirs()
            writeText("ext-slot1")
        }
        val slot2TokenFile = File(slot2FilesDir, "session/token.dat").apply {
            parentFile.mkdirs()
            writeText("slot2-auth-token")
        }

        // 1. Lossless overlay upgrade / remark edit (seedVersion 2, wipeDataOnApply = false):
        //    preserves ALL local login files AND keeps VirtualDeviceProfile unchanged
        val upgradedSeed1 = initialSeed1.copy(
            seedVersion = 2,
            cloneDisplayName = "张三主号",
            customRemark = "张三主号",
            sourceVersionCode = 200L,
            wipeDataOnApply = false,
        )
        val upgradeBoot = StubRuntime.bootstrap(
            seedJson = CloneSeedCodec.encode(upgradedSeed1),
            privateStorageDir = slot1FilesDir,
            sourceAppProbe = { sourceInfoV2 },
            additionalDataDirsToWipe = listOf(slot1PrefsDir, slot1DbDir, slot1ExtDir),
        ) as BootstrapDecision.LaunchSourceApp

        assertFalse("Lossless upgrade must NOT wipe local data", upgradeBoot.performedSelfWipe)
        assertEquals("张三主号", upgradeBoot.seed.cloneDisplayName)
        assertEquals("张三主号", upgradeBoot.seed.customRemark)
        assertEquals(200L, upgradeBoot.seed.sourceVersionCode)
        assertEquals(profile1, upgradeBoot.virtualDeviceProfile)
        assertTrue("Slot #1 token must survive lossless upgrade", slot1TokenFile.isFile)
        assertTrue("Slot #1 shared_prefs must survive lossless upgrade", slot1PrefsFile.isFile)
        assertTrue("Slot #1 databases must survive lossless upgrade", slot1DbFile.isFile)
        assertTrue("Slot #1 external files must survive lossless upgrade", slot1ExtFile.isFile)

        // 2. Non-Shizuku device reset (seedVersion 3, wipeDataOnApply = true, fresh VirtualDeviceProfile):
        //    wipes ALL slot #1 local data dirs & rotates ANDROID_ID / OAID while sibling slot #2 stays intact
        val resetProfile = StubRuntime.generateVirtualDeviceProfile()
        val resetSeedJson = CloneSeedCodec.encode(
            upgradedSeed1.copy(
                seedVersion = 3,
                virtualDeviceProfile = resetProfile,
                wipeDataOnApply = true,
            ),
        )
        val resetBoot = StubRuntime.bootstrap(
            seedJson = resetSeedJson,
            privateStorageDir = slot1FilesDir,
            sourceAppProbe = { sourceInfoV2 },
            additionalDataDirsToWipe = listOf(slot1PrefsDir, slot1DbDir, slot1ExtDir),
        ) as BootstrapDecision.LaunchSourceApp

        assertTrue("Device reset seed must execute first-frame self-wipe", resetBoot.performedSelfWipe)
        assertEquals(resetProfile, resetBoot.virtualDeviceProfile)
        assertFalse(profile1.androidId == resetBoot.virtualDeviceProfile.androidId)
        assertFalse(profile1.oaid == resetBoot.virtualDeviceProfile.oaid)
        assertFalse("Slot #1 token must be wiped on reset", slot1TokenFile.exists())
        assertFalse("Slot #1 shared_prefs must be wiped on reset", slot1PrefsFile.exists())
        assertFalse("Slot #1 databases must be wiped on reset", slot1DbFile.exists())
        assertFalse("Slot #1 external files must be wiped on reset", slot1ExtFile.exists())

        // Sibling slot #2 is completely unaffected
        assertTrue("Sibling slot #2 login data must remain intact", slot2TokenFile.isFile)
        val slot2BootAfter = StubRuntime.bootstrap(
            seedJson = CloneSeedCodec.encode(initialSeed2),
            privateStorageDir = slot2FilesDir,
            sourceAppProbe = { sourceInfoV2 },
        ) as BootstrapDecision.LaunchSourceApp
        assertEquals(profile2, slot2BootAfter.virtualDeviceProfile)

        // 3. Subsequent cold start of slot #1 with the SAME reset APK asset (seedVersion 3, wipeDataOnApply = true)
        //    must NOT wipe newly logged-in data again
        val postResetLoginFile = File(slot1FilesDir, "session/new_user.dat").apply {
            parentFile.mkdirs()
            writeText("new-user-session")
        }
        val postResetBoot = StubRuntime.bootstrap(
            seedJson = resetSeedJson,
            privateStorageDir = slot1FilesDir,
            sourceAppProbe = { sourceInfoV2 },
            additionalDataDirsToWipe = listOf(slot1PrefsDir, slot1DbDir, slot1ExtDir),
        ) as BootstrapDecision.LaunchSourceApp

        assertFalse("Subsequent boot after reset must NOT wipe again", postResetBoot.performedSelfWipe)
        assertTrue("New login session after reset must persist", postResetLoginFile.isFile)
        assertEquals(resetProfile, postResetBoot.virtualDeviceProfile)

        // 4. Pending resetGeneration survives a follow-up remark/upgrade overlay before next launch,
        //    and also wipes even if ic_clone_state.json was missing/corrupted
        val pendingResetProfile = StubRuntime.generateVirtualDeviceProfile()
        val remarkAfterResetSeedJson = CloneSeedCodec.encode(
            upgradedSeed1.copy(
                seedVersion = 5,
                cloneDisplayName = "重置后改备注",
                customRemark = "重置后改备注",
                virtualDeviceProfile = pendingResetProfile,
                wipeDataOnApply = false,
                resetGeneration = 2,
            ),
        )
        val remarkAfterResetBoot = StubRuntime.bootstrap(
            seedJson = remarkAfterResetSeedJson,
            privateStorageDir = slot1FilesDir,
            sourceAppProbe = { sourceInfoV2 },
            additionalDataDirsToWipe = listOf(slot1PrefsDir, slot1DbDir, slot1ExtDir),
        ) as BootstrapDecision.LaunchSourceApp
        assertTrue("Pending resetGeneration must still trigger self-wipe after a follow-up remark overlay", remarkAfterResetBoot.performedSelfWipe)
        assertFalse("Old post-reset session must be wiped when resetGeneration increases", postResetLoginFile.exists())
        assertEquals(pendingResetProfile, remarkAfterResetBoot.virtualDeviceProfile)

        // Missing/corrupted ic_clone_state.json with wipeDataOnApply=true still wipes residual data dirs
        val corruptPrefsFile = File(slot1PrefsDir, "residual.xml").apply { writeText("stale") }
        File(slot1FilesDir, "ic_clone_state.json").writeText("{corrupt")
        val corruptStateBoot = StubRuntime.bootstrap(
            seedJson = resetSeedJson,
            privateStorageDir = slot1FilesDir,
            sourceAppProbe = { sourceInfoV2 },
            additionalDataDirsToWipe = listOf(slot1PrefsDir),
        ) as BootstrapDecision.LaunchSourceApp
        assertTrue("Corrupt state file with reset seed must still self-wipe residual dirs", corruptStateBoot.performedSelfWipe)
        assertFalse("Residual shared_prefs must be wiped when state file is corrupt", corruptPrefsFile.exists())
    }

    @Test
    fun interceptsAndroidIdVivoIdProviderAndHardwareSerialWhilePassingThroughSettingsGpsAndSensors() {
        val profile = VirtualDeviceProfile(
            androidId = "1a2b3c4d5e6f7081",
            oaid = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90",
            vaid = "1111222233334444555566667777888899990000aaaabbbbccccddddeeeeffff",
            aaid = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210",
            hardwareSerial = "9Z8Y7X6W5V4U3T2",
        )

        // 1. Settings.Secure.ANDROID_ID via IContentProvider.call
        assertEquals(
            DeviceIdentifierDecision.SpoofString(profile.androidId),
            StubRuntime.resolveSettingsCall("settings", "GET_secure", "android_id", profile),
        )
        assertEquals(
            DeviceIdentifierDecision.SpoofString(profile.androidId),
            StubRuntime.resolveSettingsCall(null, "GET_secure", "android_id", profile),
        )
        assertEquals(
            DeviceIdentifierDecision.SpoofString(profile.androidId),
            StubRuntime.resolveSettingsCall("0@settings", "GET_secure", "android_id", profile),
        )
        // Other settings keys pass through untouched
        assertEquals(
            DeviceIdentifierDecision.PassThrough,
            StubRuntime.resolveSettingsCall("settings", "GET_secure", "location_mode", profile),
        )
        assertEquals(
            DeviceIdentifierDecision.PassThrough,
            StubRuntime.resolveSettingsCall("settings", "GET_global", "android_id", profile),
        )

        // 2. vivo OriginOS 5 IdProvider (OAID, VAID, AAID, OAIDSTATUS, UDID) via ContentProvider.query
        assertEquals(
            DeviceIdentifierCursorDecision.SpoofRow(
                columns = listOf("id", "key", "value"),
                values = listOf(0, "OAID", profile.oaid),
            ),
            StubRuntime.resolveDeviceIdentifierQuery(
                authority = "com.vivo.vms.IdProvider",
                path = "/IdentifierId/OAID",
                selection = null,
                selectionArgs = null,
                projection = null,
                profile = profile,
            ),
        )
        assertEquals(
            DeviceIdentifierCursorDecision.SpoofRow(
                columns = listOf("value"),
                values = listOf(profile.oaid),
            ),
            StubRuntime.resolveDeviceIdentifierQuery(
                authority = "com.vivo.vms.IdProvider",
                path = "/IdentifierId/OAID",
                selection = null,
                selectionArgs = null,
                projection = listOf("value"),
                profile = profile,
            ),
        )
        assertEquals(
            DeviceIdentifierCursorDecision.SpoofRow(
                columns = listOf("value"),
                values = listOf(profile.oaid),
            ),
            StubRuntime.resolveDeviceIdentifierQuery(
                authority = "0@com.vivo.vms.IdProvider",
                path = "/IdentifierId/OAID",
                selection = null,
                selectionArgs = null,
                projection = listOf("value"),
                profile = profile,
            ),
        )
        assertEquals(
            DeviceIdentifierCursorDecision.SpoofRow(
                columns = listOf("id", "key", "value"),
                values = listOf(0, "VAID", profile.vaid),
            ),
            StubRuntime.resolveDeviceIdentifierQuery(
                authority = "com.vivo.vms.IdProvider",
                path = "/IdentifierId/VAID_com.zjwh.android_wh_physicalfitness",
                selection = null,
                selectionArgs = null,
                projection = null,
                profile = profile,
            ),
        )
        assertEquals(
            DeviceIdentifierCursorDecision.SpoofRow(
                columns = listOf("id", "key", "value"),
                values = listOf(0, "AAID", profile.aaid),
            ),
            StubRuntime.resolveDeviceIdentifierQuery(
                authority = "com.vivo.vms.IdProvider",
                path = "/IdentifierId/AAID_com.zjwh.android_wh_physicalfitness",
                selection = null,
                selectionArgs = null,
                projection = null,
                profile = profile,
            ),
        )
        assertEquals(
            DeviceIdentifierCursorDecision.SpoofRow(
                columns = listOf("id", "key", "value"),
                values = listOf(0, "OAIDSTATUS", "0"),
            ),
            StubRuntime.resolveDeviceIdentifierQuery(
                authority = "com.vivo.vms.IdProvider",
                path = "/IdentifierId/OAIDSTATUS",
                selection = null,
                selectionArgs = null,
                projection = null,
                profile = profile,
            ),
        )
        assertEquals(
            DeviceIdentifierCursorDecision.SpoofEmpty(columns = listOf("id", "key", "value")),
            StubRuntime.resolveDeviceIdentifierQuery(
                authority = "com.vivo.vms.IdProvider",
                path = "/IdentifierId/UDID",
                selection = null,
                selectionArgs = null,
                projection = null,
                profile = profile,
            ),
        )

        // 3. Settings.Secure.ANDROID_ID via ContentResolver.query (direct URI or selectionArgs)
        assertEquals(
            DeviceIdentifierCursorDecision.SpoofRow(
                columns = listOf("name", "value"),
                values = listOf("android_id", profile.androidId),
            ),
            StubRuntime.resolveDeviceIdentifierQuery(
                authority = "settings",
                path = "/secure/android_id",
                selection = null,
                selectionArgs = null,
                projection = null,
                profile = profile,
            ),
        )
        assertEquals(
            DeviceIdentifierCursorDecision.SpoofRow(
                columns = listOf("value"),
                values = listOf(profile.androidId),
            ),
            StubRuntime.resolveDeviceIdentifierQuery(
                authority = "settings",
                path = "/secure",
                selection = "name=?",
                selectionArgs = listOf("android_id"),
                projection = listOf("value"),
                profile = profile,
            ),
        )
        assertEquals(
            DeviceIdentifierCursorDecision.PassThrough,
            StubRuntime.resolveDeviceIdentifierQuery(
                authority = "settings",
                path = "/secure",
                selection = "name=?",
                selectionArgs = listOf("location_mode"),
                projection = listOf("value"),
                profile = profile,
            ),
        )
        assertEquals(
            DeviceIdentifierCursorDecision.PassThrough,
            StubRuntime.resolveDeviceIdentifierQuery(
                authority = "media",
                path = "/external/images/media",
                selection = null,
                selectionArgs = null,
                projection = null,
                profile = profile,
            ),
        )

        // 4. Hardware serial intercepted; real GPS & motion sensors pass through untouched
        assertEquals(
            DeviceIdentifierDecision.SpoofString(profile.hardwareSerial),
            StubRuntime.resolveDeviceIdentifierServiceCall(
                serviceInterface = "android.os.IDeviceIdentifiersPolicyService",
                methodName = "getSerialForPackage",
                profile = profile,
            ),
        )
        assertEquals(
            DeviceIdentifierDecision.SpoofString(profile.hardwareSerial),
            StubRuntime.resolveDeviceIdentifierServiceCall(
                serviceInterface = "android.os.IDeviceIdentifiersPolicyService",
                methodName = "getSerial",
                profile = profile,
            ),
        )
        assertEquals(
            DeviceIdentifierDecision.PassThrough,
            StubRuntime.resolveDeviceIdentifierServiceCall(
                serviceInterface = "android.location.ILocationManager",
                methodName = "getLastLocation",
                profile = profile,
            ),
        )
        assertEquals(
            DeviceIdentifierDecision.PassThrough,
            StubRuntime.resolveDeviceIdentifierServiceCall(
                serviceInterface = "android.frameworks.sensorservice.ISensorManager",
                methodName = "getSensorList",
                profile = profile,
            ),
        )
    }

    @Test
    fun resolvesAndMergesSplitApksIntoCodeResourcesAndArm64NativeLibraryLoadPlan() {
        val baseApk = createDummyApk(
            "base.apk",
            entries = listOf("classes.dex", "classes2.dex", "resources.arsc"),
        )
        val featureSplit = createDummyApk(
            "split_feature_running.apk",
            entries = listOf("classes.dex", "resources.arsc", "lib/arm64-v8a/libmap_nav.so"),
        )
        val arm64Split = createDummyApk(
            "split_config.arm64_v8a.apk",
            entries = listOf("lib/arm64-v8a/libflutter.so", "lib/arm64-v8a/libapp.so"),
        )
        val zhSplit = createDummyApk(
            "split_config.zh.apk",
            entries = listOf("resources.arsc", "res/values-zh/strings.xml"),
        )
        val xxhdpiSplit = createDummyApk(
            "split_config.xxhdpi.apk",
            entries = listOf("resources.arsc", "res/drawable-xxhdpi/ic_logo.png"),
        )
        val arm32OnlySplit = createDummyApk(
            "split_config.armeabi_v7a.apk",
            entries = listOf("lib/armeabi-v7a/liblegacy.so"),
        )

        val splitSourceInfo = SourceAppRuntimeInfo(
            packageName = "com.example.splitapp",
            versionCode = 100L,
            baseApkPath = baseApk.absolutePath,
            splitApkPaths = listOf(
                featureSplit.absolutePath,
                arm64Split.absolutePath,
                zhSplit.absolutePath,
                xxhdpiSplit.absolutePath,
                arm32OnlySplit.absolutePath,
                // Duplicates & base repeat must be deduplicated cleanly
                zhSplit.absolutePath,
                baseApk.absolutePath,
                "   ",
            ),
            splitNames = listOf(
                "feature_running",
                "config.arm64_v8a",
                "config.zh",
                "config.xxhdpi",
                "config.armeabi_v7a",
                "config.zh_dup",
                "base_dup",
                "blank_dup",
            ),
            nativeLibraryDir = "/data/app/com.example.splitapp/lib/arm64",
        )

        val plan = StubRuntime.resolveSourceApkLoadPlan(splitSourceInfo)

        assertEquals(baseApk.absolutePath, plan.baseApkPath)
        assertEquals(
            listOf(
                featureSplit.absolutePath,
                arm64Split.absolutePath,
                zhSplit.absolutePath,
                xxhdpiSplit.absolutePath,
                arm32OnlySplit.absolutePath,
            ),
            plan.splitApkPaths,
        )
        assertEquals(
            listOf(
                "feature_running",
                "config.arm64_v8a",
                "config.zh",
                "config.xxhdpi",
                "config.armeabi_v7a",
            ),
            plan.splitNames,
        )
        // Code DEX path includes base + code-bearing feature split (not resource-only/lib-only splits)
        assertEquals(
            listOf(baseApk.absolutePath, featureSplit.absolutePath),
            plan.codeApkPaths,
        )
        assertEquals(
            listOf(baseApk.absolutePath, featureSplit.absolutePath).joinToString(File.pathSeparator),
            plan.dexPath,
        )
        // Resources merge ALL splits (base + feature + zh + xxhdpi + abi splits)
        assertEquals(
            listOf(
                baseApk.absolutePath,
                featureSplit.absolutePath,
                arm64Split.absolutePath,
                zhSplit.absolutePath,
                xxhdpiSplit.absolutePath,
                arm32OnlySplit.absolutePath,
            ),
            plan.resourceApkPaths,
        )
        // Native libs include nativeLibraryDir + arm64-v8a-bearing APKs only (never armeabi-v7a-only split)
        assertEquals(
            listOf(
                "/data/app/com.example.splitapp/lib/arm64",
                "${featureSplit.absolutePath}!/lib/arm64-v8a",
                "${arm64Split.absolutePath}!/lib/arm64-v8a",
            ),
            plan.nativeLibrarySearchPaths,
        )
        assertEquals(
            plan.nativeLibrarySearchPaths.joinToString(File.pathSeparator),
            plan.nativeLibrarySearchPath,
        )

        // Abstract (non-existent on JVM host) paths still resolve gracefully including all APKs
        val virtualInfo = SourceAppRuntimeInfo(
            packageName = "com.example.virtual",
            versionCode = 1L,
            baseApkPath = "/data/app/com.example.virtual/base.apk",
            splitApkPaths = listOf("/data/app/com.example.virtual/split_config.arm64_v8a.apk"),
            nativeLibraryDir = "/data/app/com.example.virtual/lib/arm64",
        )
        val virtualPlan = StubRuntime.resolveSourceApkLoadPlan(virtualInfo)
        assertEquals(
            listOf("/data/app/com.example.virtual/base.apk", "/data/app/com.example.virtual/split_config.arm64_v8a.apk"),
            virtualPlan.codeApkPaths,
        )
        assertEquals(
            listOf(
                "/data/app/com.example.virtual/lib/arm64",
                "/data/app/com.example.virtual/base.apk!/lib/arm64-v8a",
                "/data/app/com.example.virtual/split_config.arm64_v8a.apk!/lib/arm64-v8a",
            ),
            virtualPlan.nativeLibrarySearchPaths,
        )
    }

    @Test
    fun sanitizesJsonCredentialsAndReadsLatestCrashSnapshotWithTimestamp() {
        val privateDir = tempFolder.newFolder("clone_crash_snapshot")
        assertEquals(null, StubRuntime.readLatestCrashSnapshot(privateDir))

        val rawText = """
            {"account":"student2026","username":"zhangsan","password":"My\"Escaped\"Pwd!99","accessToken":"tok_abc_12345","sessionId":"sess_98765","oaid":"aabbccdd11223344aabbccdd11223344"}
            password="QuotedSecretPassword" token='SingleQuotedToken' userId=2026001234
            Authorization: Basic dXNlcjpwYXNzMTIz
            phone=13987654321 email=bob@campus.edu.cn
            signingCertificateSha256=0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef
        """.trimIndent()

        val sanitized = StubRuntime.sanitizeDiagnosticText(rawText)
        assertFalse("Must redact JSON account", sanitized.contains("student2026"))
        assertFalse("Must redact JSON username", sanitized.contains("zhangsan"))
        assertFalse("Must redact escaped-quote JSON password", sanitized.contains("Escaped"))
        assertFalse("Must redact double-quoted key=value password", sanitized.contains("QuotedSecretPassword"))
        assertFalse("Must redact single-quoted key=value token", sanitized.contains("SingleQuotedToken"))
        assertFalse("Must redact userId", sanitized.contains("2026001234"))
        assertFalse("Must redact JSON accessToken", sanitized.contains("tok_abc_12345"))
        assertFalse("Must redact JSON sessionId", sanitized.contains("sess_98765"))
        assertFalse("Must redact JSON oaid", sanitized.contains("aabbccdd11223344aabbccdd11223344"))
        assertFalse("Must redact Basic auth credentials", sanitized.contains("dXNlcjpwYXNzMTIz"))
        assertFalse("Must redact phone number", sanitized.contains("13987654321"))
        assertFalse("Must redact email", sanitized.contains("bob@campus.edu.cn"))
        assertTrue(
            "Must preserve non-sensitive signing fingerprint",
            sanitized.contains("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"),
        )

        val record = StubRuntime.recordCrash(
            privateStorageDir = privateDir,
            threadName = "main",
            throwable = RuntimeException("""{"password":"HiddenLoginPwd","accessToken":"SecretJwtLike"}"""),
            clonePackageName = "com.infinitecloner.clone.cn_ulearning_yxy_12345678.s1",
            targetPackageName = "cn.ulearning.yxy",
        )
        val snapshot = StubRuntime.readLatestCrashSnapshot(privateDir)
        assertNotNull(snapshot)
        assertEquals(record.sanitizedSummary, snapshot!!.sanitizedSummary)
        assertTrue("Snapshot timestamp must be positive", snapshot.recordedAtEpochMs > 0L)
        assertFalse(snapshot.sanitizedSummary.contains("HiddenLoginPwd"))
        assertFalse(snapshot.sanitizedSummary.contains("SecretJwtLike"))
    }

    private fun createDummyApk(name: String, entries: List<String>): File {
        val file = tempFolder.newFile(name)
        ZipOutputStream(file.outputStream()).use { zos ->
            for (entry in entries) {
                zos.putNextEntry(ZipEntry(entry))
                zos.write(byteArrayOf(0x01, 0x02, 0x03))
                zos.closeEntry()
            }
        }
        return file
    }
}
