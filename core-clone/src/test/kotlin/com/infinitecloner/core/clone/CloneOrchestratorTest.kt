package com.infinitecloner.core.clone

import com.android.apksig.ApkVerifier
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO

class CloneOrchestratorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun listsNonSystemSourceAppsAndBlocks32BitOnlyAppsFromCloneCreation() {
        val pureJavaApk = createDummyApk("pure_java.apk", entries = listOf("classes.dex"))
        val arm64Apk = createDummyApk(
            "arm64_app.apk",
            entries = listOf("classes.dex", "lib/armeabi-v7a/libfoo.so", "lib/arm64-v8a/libfoo.so"),
        )
        val arm32OnlyApk = createDummyApk(
            "arm32_only.apk",
            entries = listOf("classes.dex", "lib/armeabi-v7a/liblegacy.so"),
        )
        val systemApk = createDummyApk("system_app.apk", entries = listOf("classes.dex"))

        val fakeGateway = FakeClonePlatformGateway(
            apps = listOf(
                InstalledSourceApp(
                    packageName = "mark.via",
                    displayName = "Via",
                    versionName = "6.8.0",
                    versionCode = 20251024L,
                    baseApkPath = pureJavaApk,
                    isSystemApp = false,
                ),
                InstalledSourceApp(
                    packageName = "com.example.modern64",
                    displayName = "Modern64",
                    versionName = "2.1.0",
                    versionCode = 21L,
                    baseApkPath = arm64Apk,
                    isSystemApp = false,
                ),
                InstalledSourceApp(
                    packageName = "com.example.legacy32",
                    displayName = "Legacy32",
                    versionName = "1.0.0",
                    versionCode = 1L,
                    baseApkPath = arm32OnlyApk,
                    isSystemApp = false,
                ),
                InstalledSourceApp(
                    packageName = "com.android.settings",
                    displayName = "Settings",
                    versionName = "15",
                    versionCode = 35L,
                    baseApkPath = systemApk,
                    isSystemApp = true,
                ),
            ),
        )

        val orchestrator = CloneOrchestrator(
            platformGateway = fakeGateway,
            storageDir = tempFolder.newFolder("storage"),
            stubTemplateApkProvider = { tempFolder.newFile("unused_stub.apk") },
        )

        val catalog = orchestrator.listSourceApps()

        assertEquals(3, catalog.size)
        assertFalse(catalog.any { it.packageName == "com.android.settings" })

        val viaItem = catalog.single { it.packageName == "mark.via" }
        assertEquals(AbiCompatibility.COMPATIBLE, viaItem.abiCompatibility)
        assertTrue(viaItem.canCreateClone)

        val modernItem = catalog.single { it.packageName == "com.example.modern64" }
        assertEquals(AbiCompatibility.COMPATIBLE, modernItem.abiCompatibility)
        assertTrue(modernItem.canCreateClone)

        val legacyItem = catalog.single { it.packageName == "com.example.legacy32" }
        assertEquals(AbiCompatibility.INCOMPATIBLE_32BIT_ONLY, legacyItem.abiCompatibility)
        assertFalse(legacyItem.canCreateClone)
        assertNotNull(legacyItem.incompatibilityReason)
        assertTrue(legacyItem.incompatibilityReason!!.contains("32"))

        try {
            orchestrator.createClone(sourcePackageName = "com.example.legacy32", slotNumber = 1)
            fail("Expected IncompatibleSourceAppException for 32-bit-only source app")
        } catch (expected: IncompatibleSourceAppException) {
            assertEquals("com.example.legacy32", expected.packageName)
            assertTrue(expected.message!!.contains("32"))
        }

        assertTrue(fakeGateway.installRequests.isEmpty())
    }

    @Test
    fun initializesPerDeviceUniqueSigningKeyOnceAndPersistsAcrossRestarts() {
        val deviceOneStorage = tempFolder.newFolder("device_one")
        val deviceTwoStorage = tempFolder.newFolder("device_two")
        val emptyGateway = FakeClonePlatformGateway(emptyList())

        val firstLaunch = CloneOrchestrator(
            platformGateway = emptyGateway,
            storageDir = deviceOneStorage,
            stubTemplateApkProvider = { tempFolder.newFile("unused_1.apk") },
        )
        val firstFingerprint = firstLaunch.signingCertificateSha256()

        assertTrue(
            "Expected 64-char hex SHA-256 fingerprint, got: $firstFingerprint",
            firstFingerprint.matches(Regex("^[0-9a-f]{64}$")),
        )

        val secondLaunchSameDevice = CloneOrchestrator(
            platformGateway = emptyGateway,
            storageDir = deviceOneStorage,
            stubTemplateApkProvider = { tempFolder.newFile("unused_2.apk") },
        )
        assertEquals(firstFingerprint, secondLaunchSameDevice.signingCertificateSha256())

        val otherDevice = CloneOrchestrator(
            platformGateway = emptyGateway,
            storageDir = deviceTwoStorage,
            stubTemplateApkProvider = { tempFolder.newFile("unused_3.apk") },
        )
        val otherDeviceFingerprint = otherDevice.signingCertificateSha256()
        assertFalse(
            "Two independent devices must not share the same signing certificate",
            firstFingerprint == otherDeviceFingerprint,
        )
    }

    @Test
    fun buildsV2V3SignedCloneApkWithRewrittenManifestUniqueAuthoritiesAndAutonomousSeed() {
        val sourceApk = createDummyApk("via_source.apk", entries = listOf("classes.dex"))
        val stubFixture = loadStubTemplateFixture()
        val fakeGateway = FakeClonePlatformGateway(
            apps = listOf(
                InstalledSourceApp(
                    packageName = "mark.via",
                    displayName = "Via",
                    versionName = "6.8.0",
                    versionCode = 20251024L,
                    baseApkPath = sourceApk,
                    requestedPermissions = listOf(
                        "android.permission.INTERNET",
                        "android.permission.CAMERA",
                        "android.permission.QUERY_ALL_PACKAGES",
                    ),
                ),
            ),
        )

        val orchestrator = CloneOrchestrator(
            platformGateway = fakeGateway,
            storageDir = tempFolder.newFolder("clone_storage"),
            stubTemplateApkProvider = { stubFixture },
        )

        val slot1 = orchestrator.createClone(sourcePackageName = "mark.via", slotNumber = 1)
        val slot2 = orchestrator.createClone(sourcePackageName = "mark.via", slotNumber = 2)

        assertTrue(slot1.apkFile.isFile)
        assertTrue("Clone APK should be compact (< 5 MB)", slot1.apkFile.length() < 5L * 1024 * 1024)
        assertEquals("mark.via", slot1.sourcePackageName)
        assertEquals(1, slot1.slotNumber)
        assertEquals("Via #1", slot1.displayName)
        assertTrue(slot1.installDispatched)
        assertNotEquals("mark.via", slot1.clonePackageName)
        assertNotEquals(CloneOrchestrator.STUB_TEMPLATE_PACKAGE, slot1.clonePackageName)
        assertNotEquals(slot1.clonePackageName, slot2.clonePackageName)
        assertEquals(slot1.signingCertificateSha256, slot2.signingCertificateSha256)
        assertEquals(orchestrator.signingCertificateSha256(), slot1.signingCertificateSha256)
        assertEquals(2, fakeGateway.installRequests.size)

        // Official Android V2 (API 24-27) + V3 (API 28-35 / Android 15) signature verification via apksig
        val verifyResult = ApkVerifier.Builder(slot1.apkFile)
            .setMinCheckedPlatformVersion(24)
            .setMaxCheckedPlatformVersion(35)
            .build()
            .verify()
        assertTrue("APK verification failed: ${verifyResult.errors}", verifyResult.isVerified)
        assertTrue("Expected V2 signature", verifyResult.isVerifiedUsingV2Scheme)
        assertTrue("Expected V3 signature", verifyResult.isVerifiedUsingV3Scheme)
        val verifiedCertSha256 = sha256Hex(verifyResult.signerCertificates.single().encoded)
        assertEquals(orchestrator.signingCertificateSha256(), verifiedCertSha256)

        // Verify Android 15 resources.arsc uncompressed + 4-byte aligned, autonomous seed, and rewritten binary manifest
        ZipFile(slot1.apkFile).use { zip ->
            val arscEntry = zip.getEntry("resources.arsc")
            assertNotNull("resources.arsc must be present", arscEntry)
            assertEquals("resources.arsc must be STORED for Android 11-15", ZipEntry.STORED, arscEntry.method)
            val arscDataOffset = findZipEntryDataOffset(slot1.apkFile, "resources.arsc")
            assertEquals("resources.arsc payload must be 4-byte aligned", 0L, arscDataOffset % 4L)

            val seedEntry = zip.getEntry("assets/ic_clone_seed.json")
            assertNotNull("assets/ic_clone_seed.json must be embedded", seedEntry)
            val seedJson = zip.getInputStream(seedEntry).bufferedReader(Charsets.UTF_8).readText()
            assertTrue(seedJson.contains("\"targetPackageName\":\"mark.via\""))
            assertTrue(seedJson.contains("\"clonePackageName\":\"${slot1.clonePackageName}\""))
            assertTrue(seedJson.contains("\"slotNumber\":1"))

            val manifestBytes = zip.getInputStream(zip.getEntry("AndroidManifest.xml")).readBytes()
            val decoded = BinaryManifestInspector.inspect(manifestBytes)
            assertEquals(slot1.clonePackageName, decoded.packageName)
            assertEquals("Via #1", decoded.applicationLabel)
            assertTrue(
                "Provider authorities must be rewritten and unique per clone",
                decoded.providerAuthorities.isNotEmpty() &&
                    decoded.providerAuthorities.all { auth ->
                        auth.startsWith("${slot1.clonePackageName}.") &&
                            !auth.contains(CloneOrchestrator.STUB_TEMPLATE_PACKAGE)
                    },
            )
            assertEquals(2, decoded.providerAuthorities.size)
            assertTrue("Should mirror INTERNET permission", "android.permission.INTERNET" in decoded.usesPermissions)
            assertTrue("Should mirror CAMERA permission", "android.permission.CAMERA" in decoded.usesPermissions)
            assertEquals(
                "Duplicate permissions must not be inserted twice",
                1,
                decoded.usesPermissions.count { it == "android.permission.QUERY_ALL_PACKAGES" },
            )
        }

        // Verify Slot #2 has distinct provider authorities so side-by-side install never conflicts
        val slot1Authorities = ZipFile(slot1.apkFile).use { zip ->
            BinaryManifestInspector.inspect(zip.getInputStream(zip.getEntry("AndroidManifest.xml")).readBytes()).providerAuthorities
        }
        val slot2Authorities = ZipFile(slot2.apkFile).use { zip ->
            BinaryManifestInspector.inspect(zip.getInputStream(zip.getEntry("AndroidManifest.xml")).readBytes()).providerAuthorities
        }
        assertTrue(slot1Authorities.intersect(slot2Authorities.toSet()).isEmpty())
    }

    @Test
    fun mirrorsRuntimePermissionsForegroundServiceTypesAndHotUpdatePlaceholdersIntoCloneManifest() {
        val ulearningApk = createDummyApk(
            "ulearning_source.apk",
            entries = listOf("classes.dex", "lib/arm64-v8a/liblocSDK8b.so", "assets/ijm_lib/arm64-v8a/libexec.so"),
        )
        val stubFixture = loadStubTemplateFixture()
        // location (0x08) | mediaProjection (0x20) | camera (0x40) | microphone (0x80) | mediaProcessing (0x2000)
        // specialUse (0x40000000) must be stripped since stub proxy services don't declare PROPERTY_SPECIAL_USE_FGS_SUBTYPE
        val expectedFgsMask = 0x00000008 or 0x00000020 or 0x00000040 or 0x00000080 or 0x00002000
        val sourceDeclaredFgsMask = expectedFgsMask or 0x40000000

        val fakeGateway = FakeClonePlatformGateway(
            apps = listOf(
                InstalledSourceApp(
                    packageName = "cn.ulearning.yxy",
                    displayName = "优学院",
                    versionName = "1.9.85",
                    versionCode = 20260710L,
                    baseApkPath = ulearningApk,
                    requestedPermissions = listOf(
                        "android.permission.CAMERA",
                        "android.permission.ACCESS_FINE_LOCATION",
                        "android.permission.ACCESS_COARSE_LOCATION",
                        "android.permission.RECORD_AUDIO",
                        "android.permission.POST_NOTIFICATIONS",
                        "android.permission.READ_MEDIA_IMAGES",
                        "cn.ulearning.yxy.push.permission.MESSAGE",
                    ),
                    foregroundServiceTypes = sourceDeclaredFgsMask,
                ),
            ),
        )

        val orchestrator = CloneOrchestrator(
            platformGateway = fakeGateway,
            storageDir = tempFolder.newFolder("ulearning_clone_storage"),
            stubTemplateApkProvider = { stubFixture },
        )

        val clone = orchestrator.createClone(sourcePackageName = "cn.ulearning.yxy", slotNumber = 1)

        // Android 15 V2/V3 signature remains valid after FGS and permission mirroring
        val verifyResult = ApkVerifier.Builder(clone.apkFile)
            .setMinCheckedPlatformVersion(24)
            .setMaxCheckedPlatformVersion(35)
            .build()
            .verify()
        assertTrue("APK verification failed: ${verifyResult.errors}", verifyResult.isVerified)

        ZipFile(clone.apkFile).use { zip ->
            val manifestBytes = zip.getInputStream(zip.getEntry("AndroidManifest.xml")).readBytes()
            val decoded = BinaryManifestInspector.inspect(manifestBytes)

            // Runtime permissions mirrored (custom foreign permissions excluded)
            assertTrue("CAMERA missing", "android.permission.CAMERA" in decoded.usesPermissions)
            assertTrue("ACCESS_FINE_LOCATION missing", "android.permission.ACCESS_FINE_LOCATION" in decoded.usesPermissions)
            assertTrue("RECORD_AUDIO missing", "android.permission.RECORD_AUDIO" in decoded.usesPermissions)
            assertTrue("POST_NOTIFICATIONS missing", "android.permission.POST_NOTIFICATIONS" in decoded.usesPermissions)
            assertTrue("READ_MEDIA_IMAGES missing", "android.permission.READ_MEDIA_IMAGES" in decoded.usesPermissions)
            assertFalse("Foreign custom permission should not be mirrored", "cn.ulearning.yxy.push.permission.MESSAGE" in decoded.usesPermissions)

            // Android 14/15 FOREGROUND_SERVICE & per-type permissions auto-mirrored from foregroundServiceTypes
            assertTrue("FOREGROUND_SERVICE missing", "android.permission.FOREGROUND_SERVICE" in decoded.usesPermissions)
            assertTrue("FOREGROUND_SERVICE_LOCATION missing", "android.permission.FOREGROUND_SERVICE_LOCATION" in decoded.usesPermissions)
            assertTrue("FOREGROUND_SERVICE_MEDIA_PROJECTION missing", "android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION" in decoded.usesPermissions)
            assertTrue("FOREGROUND_SERVICE_CAMERA missing", "android.permission.FOREGROUND_SERVICE_CAMERA" in decoded.usesPermissions)
            assertTrue("FOREGROUND_SERVICE_MICROPHONE missing", "android.permission.FOREGROUND_SERVICE_MICROPHONE" in decoded.usesPermissions)
            assertTrue("FOREGROUND_SERVICE_MEDIA_PROCESSING missing", "android.permission.FOREGROUND_SERVICE_MEDIA_PROCESSING" in decoded.usesPermissions)
            assertFalse("FOREGROUND_SERVICE_SPECIAL_USE must not be mirrored without subtype property", "android.permission.FOREGROUND_SERVICE_SPECIAL_USE" in decoded.usesPermissions)

            // Pre-declared hot-update placeholder components present (Activity, Service, Receiver, Provider)
            assertTrue("Expected placeholder proxy activities", decoded.activityNames.any { it.contains("StubProxyActivity") })
            assertTrue("Expected placeholder proxy services", decoded.services.any { it.name.contains("StubProxyService") })
            assertTrue("Expected placeholder proxy receiver", decoded.receiverNames.any { it.contains("StubProxyReceiver") })
            assertTrue("Expected placeholder proxy provider", decoded.providerNames.any { it.contains("StubProxyProvider") })

            // Proxy services carry the mirrored Android 14/15 foregroundServiceType bitmask
            val proxyServices = decoded.services.filter { it.name.contains("StubProxyService") }
            assertTrue(proxyServices.isNotEmpty())
            assertTrue(
                "All proxy services must declare mirrored foregroundServiceType mask 0x${expectedFgsMask.toString(16)} without specialUse, got $proxyServices",
                proxyServices.all { it.foregroundServiceType == expectedFgsMask },
            )
        }
    }

    @Test
    fun generatesUniqueFormatCompliantVirtualDeviceProfilesForEachCloneSlotAndEmbedsInSeed() {
        val sportWorldApk = createDummyApk(
            "sport_world.apk",
            entries = listOf("classes.dex", "lib/arm64-v8a/libnesec.so", "lib/arm64-v8a/libflutter.so"),
        )
        val stubFixture = loadStubTemplateFixture()
        val fakeGateway = FakeClonePlatformGateway(
            apps = listOf(
                InstalledSourceApp(
                    packageName = "com.zjwh.android_wh_physicalfitness",
                    displayName = "运动世界",
                    versionName = "7.3.70",
                    versionCode = 401L,
                    baseApkPath = sportWorldApk,
                ),
            ),
        )

        val orchestrator = CloneOrchestrator(
            platformGateway = fakeGateway,
            storageDir = tempFolder.newFolder("virtual_profile_storage"),
            stubTemplateApkProvider = { stubFixture },
        )

        val slot1 = orchestrator.createClone("com.zjwh.android_wh_physicalfitness", slotNumber = 1)
        val slot2 = orchestrator.createClone("com.zjwh.android_wh_physicalfitness", slotNumber = 2)
        val slot3 = orchestrator.createClone("com.zjwh.android_wh_physicalfitness", slotNumber = 3)

        val profiles = listOf(slot1.virtualDeviceProfile, slot2.virtualDeviceProfile, slot3.virtualDeviceProfile)
        for (profile in profiles) {
            assertTrue(
                "ANDROID_ID must be 16-char lowercase hex, got ${profile.androidId}",
                profile.androidId.matches(Regex("^[0-9a-f]{16}$")),
            )
            assertNotEquals("0000000000000000", profile.androidId)
            assertTrue(
                "vivo OAID must be 64-char lowercase hex, got ${profile.oaid}",
                profile.oaid.matches(Regex("^[0-9a-f]{64}$")),
            )
            assertNotEquals("0".repeat(64), profile.oaid)
            assertTrue(
                "vivo VAID must be 64-char lowercase hex, got ${profile.vaid}",
                profile.vaid.matches(Regex("^[0-9a-f]{64}$")),
            )
            assertTrue(
                "vivo AAID must be 64-char lowercase hex, got ${profile.aaid}",
                profile.aaid.matches(Regex("^[0-9a-f]{64}$")),
            )
            assertTrue(
                "hardwareSerial must be 15-char uppercase alphanumeric, got ${profile.hardwareSerial}",
                profile.hardwareSerial.matches(Regex("^[0-9A-Z]{15}$")),
            )
        }

        // Strict uniqueness across slots
        assertEquals(3, profiles.map { it.androidId }.toSet().size)
        assertEquals(3, profiles.map { it.oaid }.toSet().size)
        assertEquals(3, profiles.map { it.vaid }.toSet().size)
        assertEquals(3, profiles.map { it.aaid }.toSet().size)
        assertEquals(3, profiles.map { it.hardwareSerial }.toSet().size)

        // Embedded autonomously in each clone APK's assets/ic_clone_seed.json
        for (clone in listOf(slot1, slot2, slot3)) {
            ZipFile(clone.apkFile).use { zip ->
                val seedJson = zip.getInputStream(zip.getEntry("assets/ic_clone_seed.json"))
                    .bufferedReader(Charsets.UTF_8)
                    .readText()
                assertTrue(seedJson.contains("\"virtualAndroidId\":\"${clone.virtualDeviceProfile.androidId}\""))
                assertTrue(seedJson.contains("\"virtualOaid\":\"${clone.virtualDeviceProfile.oaid}\""))
                assertTrue(seedJson.contains("\"virtualVaid\":\"${clone.virtualDeviceProfile.vaid}\""))
                assertTrue(seedJson.contains("\"virtualAaid\":\"${clone.virtualDeviceProfile.aaid}\""))
                assertTrue(seedJson.contains("\"virtualHardwareSerial\":\"${clone.virtualDeviceProfile.hardwareSerial}\""))
            }
        }
    }

    @Test
    fun supportsSplitApkSourceAppsWithArm64SplitsAndBlocks32BitOnlySplitApps() {
        val compatBase = createDummyApk("split_compat_base.apk", entries = listOf("classes.dex", "resources.arsc"))
        val compatArm64 = createDummyApk("split_config.arm64_v8a.apk", entries = listOf("lib/arm64-v8a/libengine.so"))
        val compatZh = createDummyApk("split_config.zh.apk", entries = listOf("resources.arsc"))
        val compatDpi = createDummyApk("split_config.xxhdpi.apk", entries = listOf("resources.arsc"))
        val compatFeature = createDummyApk(
            "split_feature_nav.apk",
            entries = listOf("classes.dex", "resources.arsc", "lib/arm64-v8a/libnav.so"),
        )

        val legacyBase = createDummyApk("split_legacy_base.apk", entries = listOf("classes.dex", "resources.arsc"))
        val legacyArm32 = createDummyApk("split_config.armeabi_v7a.apk", entries = listOf("lib/armeabi-v7a/liblegacy.so"))

        val stubFixture = loadStubTemplateFixture()
        val fakeGateway = FakeClonePlatformGateway(
            apps = listOf(
                InstalledSourceApp(
                    packageName = "com.example.splitmodern",
                    displayName = "SplitModern",
                    versionName = "4.2.0",
                    versionCode = 420L,
                    baseApkPath = compatBase,
                    splitApkPaths = listOf(compatArm64, compatZh, compatDpi, compatFeature),
                ),
                InstalledSourceApp(
                    packageName = "com.example.splitlegacy32",
                    displayName = "SplitLegacy32",
                    versionName = "1.0.0",
                    versionCode = 10L,
                    baseApkPath = legacyBase,
                    splitApkPaths = listOf(legacyArm32),
                ),
            ),
        )

        val orchestrator = CloneOrchestrator(
            platformGateway = fakeGateway,
            storageDir = tempFolder.newFolder("split_apk_storage"),
            stubTemplateApkProvider = { stubFixture },
        )

        val catalog = orchestrator.listSourceApps()
        val modern = catalog.single { it.packageName == "com.example.splitmodern" }
        assertEquals(AbiCompatibility.COMPATIBLE, modern.abiCompatibility)
        assertTrue(modern.canCreateClone)
        assertEquals(4, modern.splitApkCount)

        val legacy = catalog.single { it.packageName == "com.example.splitlegacy32" }
        assertEquals(AbiCompatibility.INCOMPATIBLE_32BIT_ONLY, legacy.abiCompatibility)
        assertFalse(legacy.canCreateClone)
        assertEquals(1, legacy.splitApkCount)

        val created = orchestrator.createClone("com.example.splitmodern", slotNumber = 1)
        assertTrue(created.apkFile.isFile)
        val verifyResult = ApkVerifier.Builder(created.apkFile)
            .setMinCheckedPlatformVersion(24)
            .setMaxCheckedPlatformVersion(35)
            .build()
            .verify()
        assertTrue("Split clone APK signature must verify: ${verifyResult.errors}", verifyResult.isVerified)

        try {
            orchestrator.createClone("com.example.splitlegacy32", slotNumber = 1)
            fail("Expected IncompatibleSourceAppException for 32-bit-only Split APK source app")
        } catch (expected: IncompatibleSourceAppException) {
            assertEquals("com.example.splitlegacy32", expected.packageName)
        }
    }

    @Test
    fun filtersSourceAppsByNameOrPackageAllocatesAscendingSlotsSkippingOccupiedAndAppliesCustomRemark() {
        val ulearningApk = createDummyApk("ulearning_s1.apk", entries = listOf("classes.dex", "lib/arm64-v8a/liba.so"))
        val viaApk = createDummyApk("via_s1.apk", entries = listOf("classes.dex"))
        val sportApk = createDummyApk("sport_s1.apk", entries = listOf("classes.dex", "lib/arm64-v8a/libb.so"))
        val cloneApk = createDummyApk("existing_clone.apk", entries = listOf("classes.dex"))
        val stubFixture = loadStubTemplateFixture()

        val fakeGateway = FakeClonePlatformGateway(
            apps = listOf(
                InstalledSourceApp(
                    packageName = "cn.ulearning.yxy",
                    displayName = "优学院",
                    versionName = "1.9.85",
                    versionCode = 100L,
                    baseApkPath = ulearningApk,
                ),
                InstalledSourceApp(
                    packageName = "mark.via",
                    displayName = "Via 浏览器",
                    versionName = "6.8.0",
                    versionCode = 200L,
                    baseApkPath = viaApk,
                ),
                InstalledSourceApp(
                    packageName = "com.zjwh.android_wh_physicalfitness",
                    displayName = "运动世界",
                    versionName = "7.3.70",
                    versionCode = 401L,
                    baseApkPath = sportApk,
                ),
                // Occupied clone slots #1 and #3 for 优学院, and #2 for Via (must not interfere)
                InstalledSourceApp(
                    packageName = CloneOrchestrator.buildClonePackageName("cn.ulearning.yxy", 1),
                    displayName = "优学院 #1",
                    versionName = "1.0.0",
                    versionCode = 1L,
                    baseApkPath = cloneApk,
                ),
                InstalledSourceApp(
                    packageName = CloneOrchestrator.buildClonePackageName("cn.ulearning.yxy", 3),
                    displayName = "优学院 #3",
                    versionName = "1.0.0",
                    versionCode = 1L,
                    baseApkPath = cloneApk,
                ),
                InstalledSourceApp(
                    packageName = CloneOrchestrator.buildClonePackageName("mark.via", 2),
                    displayName = "Via #2",
                    versionName = "1.0.0",
                    versionCode = 1L,
                    baseApkPath = cloneApk,
                ),
            ),
        )

        val orchestrator = CloneOrchestrator(
            platformGateway = fakeGateway,
            storageDir = tempFolder.newFolder("search_slot_storage"),
            stubTemplateApkProvider = { stubFixture },
        )

        // Real-time search by display name (Chinese/English case-insensitive) and package name
        assertEquals(3, orchestrator.listSourceApps("").size)
        assertEquals(listOf("cn.ulearning.yxy"), orchestrator.listSourceApps("优学").map { it.packageName })
        assertEquals(listOf("mark.via"), orchestrator.listSourceApps("VIA").map { it.packageName })
        assertEquals(
            listOf("com.zjwh.android_wh_physicalfitness"),
            orchestrator.listSourceApps("physicalfitness").map { it.packageName },
        )
        assertTrue(orchestrator.listSourceApps("不存在的应用").isEmpty())

        // Occupied slots are scoped strictly per source app and skipped in ascending order without upper cap
        assertEquals(setOf(1, 3), orchestrator.findOccupiedSlots("cn.ulearning.yxy"))
        assertEquals(listOf(2, 4, 5, 6, 7), orchestrator.allocateNextSlots("cn.ulearning.yxy", 5))
        assertEquals(12, orchestrator.allocateNextSlots("mark.via", 12).size)
        assertEquals(listOf(1, 3, 4), orchestrator.allocateNextSlots("mark.via", 3))

        // Existing clone count is reflected on catalog items
        val ulearningItem = orchestrator.listSourceApps("优学").single()
        assertEquals(2, ulearningItem.installedCloneCount)

        // Custom remark overrides desktop title and persists into clone seed
        val remarkedClone = orchestrator.createClone(
            sourcePackageName = "cn.ulearning.yxy",
            slotNumber = 2,
            remark = "  张三的优学院  ",
        )
        assertEquals("张三的优学院", remarkedClone.displayName)
        assertEquals("张三的优学院", remarkedClone.remark)
        ZipFile(remarkedClone.apkFile).use { zip ->
            val manifest = BinaryManifestInspector.inspect(zip.getInputStream(zip.getEntry("AndroidManifest.xml")).readBytes())
            assertEquals("张三的优学院", manifest.applicationLabel)
            val seedJson = zip.getInputStream(zip.getEntry("assets/ic_clone_seed.json"))
                .bufferedReader(Charsets.UTF_8)
                .readText()
            assertTrue(seedJson.contains("\"cloneDisplayName\":\"张三的优学院\""))
            assertTrue(seedJson.contains("\"customRemark\":\"张三的优学院\""))
        }
    }

    @Test
    fun countsOccupiedCloneSlotsFromCloneSubsetAcrossLargeCatalogAndIgnoresInvalidOrOrphanClones() {
        val sharedCompatApk = createDummyApk("shared_compat.apk", entries = listOf("classes.dex", "lib/arm64-v8a/liba.so"))
        val dummyCloneApk = createDummyApk("slot_count_clone.apk", entries = listOf("classes.dex"))
        val stubFixture = loadStubTemplateFixture()

        val apps = mutableListOf<InstalledSourceApp>()
        // 300 system packages + 250 third-party source apps
        for (i in 1..300) {
            apps += InstalledSourceApp(
                packageName = "com.android.system$i",
                displayName = "System $i",
                versionName = "15",
                versionCode = 35L,
                baseApkPath = sharedCompatApk,
                isSystemApp = true,
            )
        }
        for (i in 1..250) {
            apps += InstalledSourceApp(
                packageName = "com.example.app$i",
                displayName = "App $i",
                versionName = "1.0.$i",
                versionCode = i.toLong(),
                baseApkPath = sharedCompatApk,
                isSystemApp = false,
            )
        }
        // Clones for app1 (#1, #4, #9), app2 (#2, #5), an orphan clone, and malformed clone-prefixed packages
        for (slot in listOf(1, 4, 9)) {
            apps += InstalledSourceApp(
                packageName = CloneOrchestrator.buildClonePackageName("com.example.app1", slot),
                displayName = "App 1 #$slot",
                versionName = "1.0.0",
                versionCode = 1L,
                baseApkPath = dummyCloneApk,
            )
        }
        for (slot in listOf(2, 5)) {
            apps += InstalledSourceApp(
                packageName = CloneOrchestrator.buildClonePackageName("com.example.app2", slot),
                displayName = "App 2 #$slot",
                versionName = "1.0.0",
                versionCode = 1L,
                baseApkPath = dummyCloneApk,
            )
        }
        apps += InstalledSourceApp(
            packageName = CloneOrchestrator.buildClonePackageName("com.uninstalled.orphan", 1),
            displayName = "Orphan #1",
            versionName = "1.0.0",
            versionCode = 1L,
            baseApkPath = dummyCloneApk,
        )
        apps += InstalledSourceApp(
            packageName = "${CloneOrchestrator.buildClonePackagePrefix("com.example.app1")}.s0",
            displayName = "Invalid Slot Zero",
            versionName = "1.0.0",
            versionCode = 1L,
            baseApkPath = dummyCloneApk,
        )
        apps += InstalledSourceApp(
            packageName = "${CloneOrchestrator.buildClonePackagePrefix("com.example.app1")}.sabc",
            displayName = "Invalid Non-Numeric Slot",
            versionName = "1.0.0",
            versionCode = 1L,
            baseApkPath = dummyCloneApk,
        )

        val orchestrator = CloneOrchestrator(
            platformGateway = FakeClonePlatformGateway(apps = apps),
            storageDir = tempFolder.newFolder("slot_count_catalog_storage"),
            stubTemplateApkProvider = { stubFixture },
        )

        val snapshot = orchestrator.loadWorkspaceSnapshot()
        assertEquals(250, snapshot.sourceApps.size)
        val byPkg = snapshot.sourceApps.associateBy { it.packageName }
        assertEquals(3, byPkg.getValue("com.example.app1").installedCloneCount)
        assertEquals(2, byPkg.getValue("com.example.app2").installedCloneCount)
        assertEquals(0, byPkg.getValue("com.example.app3").installedCloneCount)
        assertEquals(0, byPkg.getValue("com.example.app250").installedCloneCount)
    }

    @Test
    fun compositesHighContrastSlotBadgeOntoSourceIconAndEmbedsValidPngInSignedApk() {
        val sourceApk = createDummyApk("icon_source.apk", entries = listOf("classes.dex"))
        val stubFixture = loadStubTemplateFixture()
        val solidGreenIconPng = createSolidPngBytes(width = 128, height = 128, rgb = 0x22C55E)

        val fakeGateway = FakeClonePlatformGateway(
            apps = listOf(
                InstalledSourceApp(
                    packageName = "cn.ulearning.yxy",
                    displayName = "优学院",
                    versionName = "1.9.85",
                    versionCode = 100L,
                    baseApkPath = sourceApk,
                ),
                InstalledSourceApp(
                    packageName = "mark.via",
                    displayName = "Via",
                    versionName = "6.8.0",
                    versionCode = 200L,
                    baseApkPath = sourceApk,
                ),
            ),
            icons = mapOf("cn.ulearning.yxy" to solidGreenIconPng),
        )

        val orchestrator = CloneOrchestrator(
            platformGateway = fakeGateway,
            storageDir = tempFolder.newFolder("badge_icon_storage"),
            stubTemplateApkProvider = { stubFixture },
        )

        val slot1 = orchestrator.createClone("cn.ulearning.yxy", slotNumber = 1)
        val slot12 = orchestrator.createClone("cn.ulearning.yxy", slotNumber = 12)
        val fallbackIconSlot = orchestrator.createClone("mark.via", slotNumber = 3)

        val slot1IconBytes = readLauncherIconPngFromApk(slot1.apkFile)
        val slot12IconBytes = readLauncherIconPngFromApk(slot12.apkFile)
        val fallbackIconBytes = readLauncherIconPngFromApk(fallbackIconSlot.apkFile)

        // Verify distinct slot numbers produce visually distinct PNG icon artifacts
        assertFalse("Slot #1 and #12 icons must differ", slot1IconBytes.contentEquals(slot12IconBytes))

        // Decode with independent JVM ImageIO oracle
        val img1 = ImageIO.read(ByteArrayInputStream(slot1IconBytes))
        assertNotNull("Embedded slot #1 icon must be a valid PNG", img1)
        assertEquals(192, img1.width)
        assertEquals(192, img1.height)

        // Top-left preserves original source app green icon color (#22C55E)
        val topLeft = Color(img1.getRGB(24, 24), true)
        assertTrue("Top-left should preserve source green channel, got $topLeft", topLeft.green > 170 && topLeft.red < 60)

        // Bottom-right badge region contains high-contrast badge pixels (non-green crimson & crisp white glyphs/border)
        var whitePixelsInBadge = 0
        var contrastBadgeFillPixels = 0
        for (y in 120 until 188) {
            for (x in 100 until 188) {
                val c = Color(img1.getRGB(x, y), true)
                if (c.red > 230 && c.green > 230 && c.blue > 230) whitePixelsInBadge++
                if (c.red > 180 && c.green < 70 && c.blue < 90) contrastBadgeFillPixels++
            }
        }
        assertTrue("Expected crisp white border/glyph pixels in badge area, got $whitePixelsInBadge", whitePixelsInBadge > 200)
        assertTrue("Expected high-contrast badge fill pixels in badge area, got $contrastBadgeFillPixels", contrastBadgeFillPixels > 400)

        // Fallback icon (when source icon is null) still renders a valid 192x192 badged PNG
        val fallbackImg = ImageIO.read(ByteArrayInputStream(fallbackIconBytes))
        assertNotNull("Fallback icon must be a valid PNG", fallbackImg)
        assertEquals(192, fallbackImg.width)
        assertEquals(192, fallbackImg.height)

        // APK remains Android 15 V2/V3 signature verified and PNG entry is STORED + 4-byte aligned
        for (apk in listOf(slot1.apkFile, slot12.apkFile)) {
            val verify = ApkVerifier.Builder(apk)
                .setMinCheckedPlatformVersion(24)
                .setMaxCheckedPlatformVersion(35)
                .build()
                .verify()
            assertTrue("APK with badged icon must verify on Android 15: ${verify.errors}", verify.isVerified)
            ZipFile(apk).use { zip ->
                val iconEntry = zip.entries().toList().single { it.name.startsWith("res/") && it.name.endsWith(".png") }
                assertEquals(ZipEntry.STORED, iconEntry.method)
                assertEquals(0L, findZipEntryDataOffset(apk, iconEntry.name) % 4L)
            }
        }
    }

    @Test
    fun batchCreatesArbitraryCountViaShizukuSilentQueueWithProgressSkippingOccupiedSlots() {
        val ulearningApk = createDummyApk("ulearning_batch.apk", entries = listOf("classes.dex", "lib/arm64-v8a/liba.so"))
        val cloneApk = createDummyApk("existing_batch_clone.apk", entries = listOf("classes.dex"))
        val stubFixture = loadStubTemplateFixture()

        val fakeGateway = FakeClonePlatformGateway(
            apps = listOf(
                InstalledSourceApp(
                    packageName = "cn.ulearning.yxy",
                    displayName = "优学院",
                    versionName = "1.9.85",
                    versionCode = 100L,
                    baseApkPath = ulearningApk,
                ),
                InstalledSourceApp(
                    packageName = CloneOrchestrator.buildClonePackageName("cn.ulearning.yxy", 1),
                    displayName = "优学院 #1",
                    versionName = "1.0.0",
                    versionCode = 1L,
                    baseApkPath = cloneApk,
                ),
                InstalledSourceApp(
                    packageName = CloneOrchestrator.buildClonePackageName("cn.ulearning.yxy", 3),
                    displayName = "优学院 #3",
                    versionName = "1.0.0",
                    versionCode = 1L,
                    baseApkPath = cloneApk,
                ),
            ),
            icons = mapOf("cn.ulearning.yxy" to createSolidPngBytes(96, 96, 0x3B82F6)),
        )
        val fakeShizuku = FakePrivilegedApkInstaller(currentStatus = ShizukuStatus.READY)
        val orchestrator = CloneOrchestrator(
            platformGateway = fakeGateway,
            storageDir = tempFolder.newFolder("batch_shizuku_storage"),
            stubTemplateApkProvider = { stubFixture },
            privilegedInstaller = fakeShizuku,
        )

        assertEquals(ShizukuStatus.READY, orchestrator.currentShizukuStatus())
        assertEquals(InstallMode.SHIZUKU_SILENT, orchestrator.currentInstallMode())

        val progressEvents = mutableListOf<BatchCloneProgress>()
        val batch = orchestrator.createClonesBatch(
            request = BatchCloneRequest(
                sourcePackageName = "cn.ulearning.yxy",
                count = 5,
                remark = "测试班",
            ),
            onProgress = { progressEvents += it },
        )

        assertEquals("cn.ulearning.yxy", batch.sourcePackageName)
        assertEquals(5, batch.requestedCount)
        assertEquals(listOf(2, 4, 5, 6, 7), batch.allocatedSlots)
        assertEquals(5, batch.succeededCount)
        assertEquals(0, batch.failedCount)
        assertEquals(InstallMode.SHIZUKU_SILENT, batch.installModeUsed)

        // All 5 clones went exclusively through Shizuku silent queue — zero system installer popups
        assertEquals(5, fakeShizuku.silentInstallRequests.size)
        assertTrue("Expected zero system installer popups when Shizuku is READY", fakeGateway.installRequests.isEmpty())
        assertEquals(
            listOf(2, 4, 5, 6, 7).map { CloneOrchestrator.buildClonePackageName("cn.ulearning.yxy", it) },
            fakeShizuku.silentInstallRequests.map { it.second },
        )

        // Desktop titles incorporate user remark + ascending slot numbers, and every virtual device profile is unique
        assertEquals(
            listOf("测试班 #2", "测试班 #4", "测试班 #5", "测试班 #6", "测试班 #7"),
            batch.items.map { it.displayName },
        )
        assertEquals(5, batch.items.mapNotNull { it.result?.virtualDeviceProfile?.oaid }.toSet().size)
        assertEquals(5, batch.items.mapNotNull { it.result?.virtualDeviceProfile?.androidId }.toSet().size)

        // Live progress reported building -> installing -> completed for all 5 items in order
        assertEquals(15, progressEvents.size)
        assertEquals(
            listOf(1, 2, 3, 4, 5),
            progressEvents.filter { it.stage == BatchCloneStage.COMPLETED_ITEM }.map { it.currentIndex },
        )
        assertTrue(progressEvents.all { it.totalCount == 5 && it.installMode == InstallMode.SHIZUKU_SILENT })

        // Single-item batch with custom remark uses the exact remark as desktop title
        val singleBatch = orchestrator.createClonesBatch(
            BatchCloneRequest(
                sourcePackageName = "cn.ulearning.yxy",
                count = 1,
                remark = "张三主号",
            ),
        )
        assertEquals("张三主号", singleBatch.items.single().displayName)
    }

    @Test
    fun fallsBackWithoutErrorToSystemInstallerWhenShizukuUnavailableOrDropsMidQueue() {
        val sourceApk = createDummyApk("fallback_source.apk", entries = listOf("classes.dex"))
        val stubFixture = loadStubTemplateFixture()
        val sourceApp = InstalledSourceApp(
            packageName = "mark.via",
            displayName = "Via",
            versionName = "6.8.0",
            versionCode = 200L,
            baseApkPath = sourceApk,
        )

        // 1. All unavailable Shizuku states smoothly fall back to system installer without error
        for (unavailableStatus in listOf(
            ShizukuStatus.NOT_INSTALLED,
            ShizukuStatus.NOT_RUNNING,
            ShizukuStatus.PERMISSION_REQUIRED,
        )) {
            val gateway = FakeClonePlatformGateway(apps = listOf(sourceApp))
            val shizuku = FakePrivilegedApkInstaller(currentStatus = unavailableStatus)
            val orchestrator = CloneOrchestrator(
                platformGateway = gateway,
                storageDir = tempFolder.newFolder("fallback_${unavailableStatus.name}"),
                stubTemplateApkProvider = { stubFixture },
                privilegedInstaller = shizuku,
            )

            assertEquals(unavailableStatus, orchestrator.currentShizukuStatus())
            assertEquals(InstallMode.SYSTEM_INSTALLER, orchestrator.currentInstallMode())

            val batch = orchestrator.createClonesBatch(
                BatchCloneRequest(sourcePackageName = "mark.via", count = 2),
            )
            assertEquals(2, batch.succeededCount)
            assertEquals(0, batch.failedCount)
            assertEquals(InstallMode.SYSTEM_INSTALLER, batch.installModeUsed)
            assertTrue("Shizuku must not be invoked when status=$unavailableStatus", shizuku.silentInstallRequests.isEmpty())
            assertEquals(2, gateway.installRequests.size)
        }

        // 2. Mid-queue Shizuku drop triggers graceful fallback to system installer for the remaining item
        val midDropGateway = FakeClonePlatformGateway(apps = listOf(sourceApp))
        var callCount = 0
        val flakyShizuku = FakePrivilegedApkInstaller(
            currentStatus = ShizukuStatus.READY,
            onInstall = { _, _ ->
                callCount++
                if (callCount == 1) {
                    InstallOutcome(succeeded = true, mode = InstallMode.SHIZUKU_SILENT)
                } else {
                    InstallOutcome(
                        succeeded = false,
                        mode = InstallMode.SHIZUKU_SILENT,
                        message = "Shizuku binder died",
                        requiresFallback = true,
                    )
                }
            },
        )
        val midDropOrchestrator = CloneOrchestrator(
            platformGateway = midDropGateway,
            storageDir = tempFolder.newFolder("fallback_mid_drop"),
            stubTemplateApkProvider = { stubFixture },
            privilegedInstaller = flakyShizuku,
        )

        val midDropBatch = midDropOrchestrator.createClonesBatch(
            BatchCloneRequest(sourcePackageName = "mark.via", count = 2),
        )
        assertEquals(2, midDropBatch.succeededCount)
        assertEquals(InstallMode.SHIZUKU_SILENT, midDropBatch.items[0].installMode)
        assertEquals(InstallMode.SYSTEM_INSTALLER, midDropBatch.items[1].installMode)
        assertEquals(InstallMode.SYSTEM_INSTALLER, midDropBatch.installModeUsed)
        assertTrue("Mid-queue fallback must be flagged truthfully", midDropBatch.fellBackToSystemInstaller)
        assertEquals(1, midDropGateway.installRequests.size)

        // 3. System-installer fallback without unknown-sources permission opens settings once instead of spamming N times
        val noPermGateway = FakeClonePlatformGateway(
            apps = listOf(sourceApp),
            allowSystemInstalls = false,
        )
        val noPermOrchestrator = CloneOrchestrator(
            platformGateway = noPermGateway,
            storageDir = tempFolder.newFolder("fallback_no_perm"),
            stubTemplateApkProvider = { stubFixture },
        )
        val noPermBatch = noPermOrchestrator.createClonesBatch(
            BatchCloneRequest(sourcePackageName = "mark.via", count = 5),
        )
        assertEquals(0, noPermBatch.succeededCount)
        assertEquals(5, noPermBatch.failedCount)
        assertEquals(1, noPermGateway.openSettingsCallCount)
        assertTrue("Must not dispatch install intents when install permission is missing", noPermGateway.installRequests.isEmpty())
    }

    @Test
    fun groupsInstalledClonesBySourceWithProfileDigestVersionSyncStatusLaunchAndKeepAlive() {
        val ulearningApk = createDummyApk("grp_ulearning.apk", entries = listOf("classes.dex", "lib/arm64-v8a/liba.so"))
        val viaApk = createDummyApk("grp_via.apk", entries = listOf("classes.dex"))
        val orphanSourceApk = createDummyApk("grp_orphan.apk", entries = listOf("classes.dex"))
        val stubFixture = loadStubTemplateFixture()

        val gateway = FakeClonePlatformGateway(
            apps = mutableListOf(
                InstalledSourceApp(
                    packageName = "cn.ulearning.yxy",
                    displayName = "优学院",
                    versionName = "1.9.85",
                    versionCode = 100L,
                    baseApkPath = ulearningApk,
                    requestedPermissions = listOf("android.permission.INTERNET", "android.permission.CAMERA"),
                    foregroundServiceTypes = 0x00000008, // location
                ),
                InstalledSourceApp(
                    packageName = "mark.via",
                    displayName = "Via",
                    versionName = "6.8.0",
                    versionCode = 200L,
                    baseApkPath = viaApk,
                    requestedPermissions = listOf("android.permission.INTERNET"),
                ),
                InstalledSourceApp(
                    packageName = "com.example.removed",
                    displayName = "已卸载源应用",
                    versionName = "1.0.0",
                    versionCode = 10L,
                    baseApkPath = orphanSourceApk,
                ),
            ),
            autoRegisterInstalledClones = true,
        )

        val orchestrator = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = tempFolder.newFolder("grouped_overview_storage"),
            stubTemplateApkProvider = { stubFixture },
        )

        val ul1 = orchestrator.createClone("cn.ulearning.yxy", slotNumber = 1, remark = "张三主号")
        val ul2 = orchestrator.createClone("cn.ulearning.yxy", slotNumber = 2)
        val via1 = orchestrator.createClone("mark.via", slotNumber = 1, remark = "小号浏览器")
        val orphan1 = orchestrator.createClone("com.example.removed", slotNumber = 1)

        // Simulate source app changes:
        // 1) 优学院 major update adds RECORD_AUDIO permission & microphone FGS -> NEEDS_OVERLAY_UPGRADE
        gateway.updateInstalledApp("cn.ulearning.yxy") {
            it.copy(
                versionName = "2.0.0",
                versionCode = 200L,
                requestedPermissions = it.requestedPermissions + "android.permission.RECORD_AUDIO",
                foregroundServiceTypes = it.foregroundServiceTypes or 0x00000080, // microphone
            )
        }
        // 2) Via minor update bumps versionCode only without new permissions/FGS -> AUTO_HOT_SYNCED
        gateway.updateInstalledApp("mark.via") {
            it.copy(versionName = "6.8.1", versionCode = 201L)
        }
        // 3) com.example.removed is uninstalled -> SOURCE_MISSING
        gateway.removeInstalledApp("com.example.removed")

        val groups = orchestrator.listInstalledCloneGroups()
        assertEquals(3, groups.size)

        // Group needing overlay upgrade is surfaced first
        val ulGroup = groups.single { it.sourcePackageName == "cn.ulearning.yxy" }
        assertEquals(ulGroup, groups.first())
        assertEquals("优学院", ulGroup.sourceDisplayName)
        assertEquals("2.0.0", ulGroup.sourceVersionName)
        assertTrue(ulGroup.isSourceInstalled)
        assertTrue(ulGroup.needsOverlayUpgrade)
        assertTrue(ulGroup.hasVersionUpdate)
        assertEquals(2, ulGroup.pendingUpgradeCount)
        assertEquals(listOf(1, 2), ulGroup.clones.map { it.slotNumber })

        val ulClone1 = ulGroup.clones[0]
        assertEquals(ul1.clonePackageName, ulClone1.clonePackageName)
        assertEquals("张三主号", ulClone1.remark)
        assertEquals("张三主号", ulClone1.displayName)
        assertEquals(CloneVersionSyncStatus.NEEDS_OVERLAY_UPGRADE, ulClone1.syncStatus)
        assertTrue("Expected RECORD_AUDIO in addedPermissions", "android.permission.RECORD_AUDIO" in ulClone1.addedPermissions)
        assertTrue(
            "Expected FOREGROUND_SERVICE_MICROPHONE in addedPermissions",
            "android.permission.FOREGROUND_SERVICE_MICROPHONE" in ulClone1.addedPermissions,
        )
        assertEquals(0x00000080, ulClone1.addedForegroundServiceTypes)
        assertEquals(ul1.virtualDeviceProfile, ulClone1.virtualDeviceProfile)
        assertTrue(ulClone1.profileDigest.contains(ul1.virtualDeviceProfile.androidId.take(6).uppercase()))
        assertTrue(ulClone1.profileDigest.contains(ul1.virtualDeviceProfile.oaid.take(8).uppercase()))
        assertNotEquals(ulGroup.clones[0].profileDigest, ulGroup.clones[1].profileDigest)
        assertEquals(ul2.clonePackageName, ulGroup.clones[1].clonePackageName)

        // Via group shows AUTO_HOT_SYNCED
        val viaGroup = groups.single { it.sourcePackageName == "mark.via" }
        assertFalse(viaGroup.needsOverlayUpgrade)
        assertTrue(viaGroup.hasVersionUpdate)
        assertEquals(CloneVersionSyncStatus.AUTO_HOT_SYNCED, viaGroup.clones.single().syncStatus)
        assertEquals(via1.clonePackageName, viaGroup.clones.single().clonePackageName)

        // Orphan group shows SOURCE_MISSING
        val orphanGroup = groups.single { it.sourcePackageName == "com.example.removed" }
        assertFalse(orphanGroup.isSourceInstalled)
        assertEquals(CloneVersionSyncStatus.SOURCE_MISSING, orphanGroup.clones.single().syncStatus)
        assertEquals(orphan1.clonePackageName, orphanGroup.clones.single().clonePackageName)

        // Search filter matches by remark, source display name, or package name
        assertEquals(listOf("cn.ulearning.yxy"), orchestrator.listInstalledCloneGroups("张三").map { it.sourcePackageName })
        assertEquals(listOf("mark.via"), orchestrator.listInstalledCloneGroups("小号浏览器").map { it.sourcePackageName })

        // Launch & OriginOS keep-alive/permissions settings delegate to exact clone package
        assertTrue(orchestrator.launchClone(ul1.clonePackageName))
        assertEquals(listOf(ul1.clonePackageName), gateway.launchedPackages)
        assertTrue(orchestrator.openCloneKeepAliveSettings(ul1.clonePackageName))
        assertEquals(listOf(ul1.clonePackageName), gateway.keepAliveSettingsPackages)
    }

    @Test
    fun updatesRemarkAndPerformsLosslessMajorVersionOverlayUpgradePreservingProfileAndData() {
        val ulearningApk = createDummyApk("upg_ulearning.apk", entries = listOf("classes.dex", "lib/arm64-v8a/liba.so"))
        val stubFixture = loadStubTemplateFixture()

        val gateway = FakeClonePlatformGateway(
            apps = listOf(
                InstalledSourceApp(
                    packageName = "cn.ulearning.yxy",
                    displayName = "优学院",
                    versionName = "1.9.85",
                    versionCode = 100L,
                    baseApkPath = ulearningApk,
                    requestedPermissions = listOf("android.permission.INTERNET", "android.permission.CAMERA"),
                    foregroundServiceTypes = 0x00000008, // location
                ),
            ),
            icons = mapOf("cn.ulearning.yxy" to createSolidPngBytes(96, 96, 0x2563EB)),
            autoRegisterInstalledClones = true,
        )
        val shizuku = FakePrivilegedApkInstaller(
            currentStatus = ShizukuStatus.READY,
            onInstall = { apkFile, clonePkg ->
                gateway.registerInstalledApk(apkFile, clonePkg)
                InstallOutcome(succeeded = true, mode = InstallMode.SHIZUKU_SILENT)
            },
        )

        val orchestrator = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = tempFolder.newFolder("lossless_upgrade_storage"),
            stubTemplateApkProvider = { stubFixture },
            privilegedInstaller = shizuku,
        )

        val slot1 = orchestrator.createClone("cn.ulearning.yxy", slotNumber = 1, remark = "张三主号")
        val slot2 = orchestrator.createClone("cn.ulearning.yxy", slotNumber = 2)
        val originalProfile1 = slot1.virtualDeviceProfile
        val originalProfile2 = slot2.virtualDeviceProfile
        val originalCert = slot1.signingCertificateSha256

        // 1. Update remark on slot #1 -> overlays in-place without changing VirtualDeviceProfile or triggering data wipe
        val remarkUpdated = orchestrator.updateCloneRemark(slot1.clonePackageName, "  李四的新备注  ")
        assertTrue(remarkUpdated.succeeded)
        assertEquals(slot1.clonePackageName, remarkUpdated.clonePackageName)
        assertEquals("李四的新备注", remarkUpdated.displayName)
        assertEquals("李四的新备注", remarkUpdated.remark)
        assertEquals(originalCert, remarkUpdated.signingCertificateSha256)
        assertEquals(originalProfile1, remarkUpdated.virtualDeviceProfile)
        assertEquals(2, remarkUpdated.seedVersion)
        assertEquals(DataClearMode.NONE, remarkUpdated.dataClearMode)
        assertEquals(InstallMode.SHIZUKU_SILENT, remarkUpdated.installMode)

        ZipFile(remarkUpdated.apkFile!!).use { zip ->
            val manifest = BinaryManifestInspector.inspect(zip.getInputStream(zip.getEntry("AndroidManifest.xml")).readBytes())
            assertEquals(slot1.clonePackageName, manifest.packageName)
            assertEquals("李四的新备注", manifest.applicationLabel)
            val seed = com.infinitecloner.core.runtime.CloneSeedCodec.decode(
                zip.getInputStream(zip.getEntry("assets/ic_clone_seed.json")).bufferedReader(Charsets.UTF_8).readText(),
            )
            assertEquals(2, seed.seedVersion)
            assertEquals(originalProfile1, seed.virtualDeviceProfile)
            assertEquals("李四的新备注", seed.customRemark)
            assertFalse("Remark update must NEVER wipe local data", seed.wipeDataOnApply)
        }

        // Clearing remark restores default "源应用名 #槽位" while preserving VirtualDeviceProfile
        val remarkCleared = orchestrator.updateCloneRemark(slot1.clonePackageName, "   ")
        assertTrue(remarkCleared.succeeded)
        assertEquals("优学院 #1", remarkCleared.displayName)
        assertEquals(null, remarkCleared.remark)
        assertEquals(originalProfile1, remarkCleared.virtualDeviceProfile)
        assertEquals(3, remarkCleared.seedVersion)

        // Re-set a custom remark on slot #1 before major version upgrade so we verify upgrade keeps custom remarks too
        val remarkedAgain = orchestrator.updateCloneRemark(slot1.clonePackageName, "王五课代表")
        assertTrue(remarkedAgain.succeeded)

        // 2. Source app major version update adds RECORD_AUDIO & microphone FGS
        gateway.updateInstalledApp("cn.ulearning.yxy") {
            it.copy(
                versionName = "2.0.0",
                versionCode = 200L,
                requestedPermissions = it.requestedPermissions + listOf(
                    "android.permission.RECORD_AUDIO",
                    "android.permission.POST_NOTIFICATIONS",
                ),
                foregroundServiceTypes = it.foregroundServiceTypes or 0x00000080, // microphone
            )
        }
        assertTrue(orchestrator.listInstalledCloneGroups().single().needsOverlayUpgrade)

        val progressEvents = mutableListOf<BatchLifecycleProgress>()
        val upgradeBatch = orchestrator.upgradeClonesForSource(
            sourcePackageName = "cn.ulearning.yxy",
            onProgress = { progressEvents += it },
        )

        assertEquals("cn.ulearning.yxy", upgradeBatch.sourcePackageName)
        assertEquals(2, upgradeBatch.totalCount)
        assertEquals(2, upgradeBatch.succeededCount)
        assertEquals(0, upgradeBatch.failedCount)
        assertEquals(InstallMode.SHIZUKU_SILENT, upgradeBatch.installModeUsed)
        assertTrue(progressEvents.any { it.operation == BatchLifecycleOperation.OVERLAY_UPGRADE && it.stage == BatchLifecycleStage.COMPLETED_ITEM })

        // Verify slot #1 & slot #2 kept exact VirtualDeviceProfile, remarks, signing key, and synced new permissions/FGS
        val upg1 = upgradeBatch.items.single { it.slotNumber == 1 }
        val upg2 = upgradeBatch.items.single { it.slotNumber == 2 }
        assertEquals(originalProfile1, upg1.virtualDeviceProfile)
        assertEquals(originalProfile2, upg2.virtualDeviceProfile)
        assertEquals("王五课代表", upg1.displayName)
        assertEquals("优学院 #2", upg2.displayName)
        assertEquals(originalCert, upg1.signingCertificateSha256)
        assertEquals(originalCert, upg2.signingCertificateSha256)

        for (item in listOf(upg1, upg2)) {
            val verify = ApkVerifier.Builder(item.apkFile!!)
                .setMinCheckedPlatformVersion(24)
                .setMaxCheckedPlatformVersion(35)
                .build()
                .verify()
            assertTrue("Upgraded clone APK must verify V2/V3: ${verify.errors}", verify.isVerified)

            ZipFile(item.apkFile!!).use { zip ->
                val manifest = BinaryManifestInspector.inspect(zip.getInputStream(zip.getEntry("AndroidManifest.xml")).readBytes())
                assertTrue("RECORD_AUDIO must be mirrored after upgrade", "android.permission.RECORD_AUDIO" in manifest.usesPermissions)
                assertTrue("POST_NOTIFICATIONS must be mirrored after upgrade", "android.permission.POST_NOTIFICATIONS" in manifest.usesPermissions)
                assertTrue(
                    "FOREGROUND_SERVICE_MICROPHONE must be mirrored after upgrade",
                    "android.permission.FOREGROUND_SERVICE_MICROPHONE" in manifest.usesPermissions,
                )
                val seed = com.infinitecloner.core.runtime.CloneSeedCodec.decode(
                    zip.getInputStream(zip.getEntry("assets/ic_clone_seed.json")).bufferedReader(Charsets.UTF_8).readText(),
                )
                assertEquals(200L, seed.sourceVersionCode)
                assertFalse("Lossless overlay upgrade must NOT wipe local data", seed.wipeDataOnApply)
            }
        }

        // Group status is now fully SYNCED
        val syncedGroup = orchestrator.listInstalledCloneGroups().single()
        assertFalse(syncedGroup.needsOverlayUpgrade)
        assertFalse(syncedGroup.hasVersionUpdate)
        assertTrue(syncedGroup.clones.all { it.syncStatus == CloneVersionSyncStatus.SYNCED })
    }

    @Test
    fun resetsSingleCloneDeviceIdentityAndDataWithoutAffectingSiblingClones() {
        val sportApk = createDummyApk("reset_sport.apk", entries = listOf("classes.dex", "lib/arm64-v8a/libnesec.so"))
        val stubFixture = loadStubTemplateFixture()

        val gateway = FakeClonePlatformGateway(
            apps = listOf(
                InstalledSourceApp(
                    packageName = "com.zjwh.android_wh_physicalfitness",
                    displayName = "运动世界",
                    versionName = "7.3.70",
                    versionCode = 401L,
                    baseApkPath = sportApk,
                ),
            ),
            autoRegisterInstalledClones = true,
        )
        val shizuku = FakePrivilegedApkInstaller(
            currentStatus = ShizukuStatus.READY,
            onInstall = { apkFile, clonePkg ->
                gateway.registerInstalledApk(apkFile, clonePkg)
                InstallOutcome(succeeded = true, mode = InstallMode.SHIZUKU_SILENT)
            },
        )
        val storageDir = tempFolder.newFolder("device_reset_storage")
        val shizukuOrchestrator = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = storageDir,
            stubTemplateApkProvider = { stubFixture },
            privilegedInstaller = shizuku,
        )

        val slot1 = shizukuOrchestrator.createClone("com.zjwh.android_wh_physicalfitness", slotNumber = 1, remark = "运动主号")
        val slot2 = shizukuOrchestrator.createClone("com.zjwh.android_wh_physicalfitness", slotNumber = 2)
        val oldProfile1 = slot1.virtualDeviceProfile
        val oldProfile2 = slot2.virtualDeviceProfile

        // 1. Shizuku mode: resets slot #1 -> rotates ANDROID_ID/OAID, overlays APK, executes silent pm clear
        val reset1 = shizukuOrchestrator.resetCloneDevice(slot1.clonePackageName)
        assertTrue(reset1.succeeded)
        assertEquals(slot1.clonePackageName, reset1.clonePackageName)
        assertEquals("运动主号", reset1.displayName)
        assertEquals("运动主号", reset1.remark)
        assertEquals(slot1.signingCertificateSha256, reset1.signingCertificateSha256)
        assertEquals(InstallMode.SHIZUKU_SILENT, reset1.installMode)
        assertEquals(DataClearMode.SHIZUKU_PM_CLEAR, reset1.dataClearMode)
        assertEquals(listOf(slot1.clonePackageName), shizuku.clearedPackages)
        assertEquals(oldProfile1, reset1.previousVirtualDeviceProfile)
        assertNotNull(reset1.virtualDeviceProfile)
        assertNotEquals(oldProfile1.androidId, reset1.virtualDeviceProfile!!.androidId)
        assertNotEquals(oldProfile1.oaid, reset1.virtualDeviceProfile!!.oaid)
        assertEquals(2, reset1.seedVersion)

        val verify1 = ApkVerifier.Builder(reset1.apkFile!!)
            .setMinCheckedPlatformVersion(24)
            .setMaxCheckedPlatformVersion(35)
            .build()
            .verify()
        assertTrue("Reset APK must verify V2/V3: ${verify1.errors}", verify1.isVerified)

        // Sibling slot #2 is completely unaffected
        val groupAfterReset1 = shizukuOrchestrator.listInstalledCloneGroups().single()
        val clone1Info = groupAfterReset1.clones.single { it.slotNumber == 1 }
        val clone2Info = groupAfterReset1.clones.single { it.slotNumber == 2 }
        assertEquals(reset1.virtualDeviceProfile, clone1Info.virtualDeviceProfile)
        assertEquals(oldProfile2, clone2Info.virtualDeviceProfile)

        // 2. Non-Shizuku mode: resets slot #2 -> deferred first-frame self-wipe + new ANDROID_ID/OAID
        val fallbackOrchestrator = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = storageDir,
            stubTemplateApkProvider = { stubFixture },
            privilegedInstaller = FakePrivilegedApkInstaller(currentStatus = ShizukuStatus.NOT_RUNNING),
        )
        // Simulate slot #2 already booted with logged-in local files before reset
        val slot2PrivateDir = tempFolder.newFolder("slot2_runtime_private")
        val initialSlot2SeedJson = ZipFile(slot2.apkFile).use { zip ->
            zip.getInputStream(zip.getEntry("assets/ic_clone_seed.json")).bufferedReader(Charsets.UTF_8).readText()
        }
        val sourceRuntimeInfo = com.infinitecloner.core.runtime.SourceAppRuntimeInfo(
            packageName = "com.zjwh.android_wh_physicalfitness",
            versionCode = 401L,
            baseApkPath = sportApk.absolutePath,
            launcherActivityName = "com.zjwh.SplashActivity",
        )
        com.infinitecloner.core.runtime.StubRuntime.bootstrap(
            seedJson = initialSlot2SeedJson,
            privateStorageDir = slot2PrivateDir,
        ) { sourceRuntimeInfo }
        val slot2LoginFile = File(slot2PrivateDir, "login_state.dat").apply { writeText("old-account-session") }

        val reset2 = fallbackOrchestrator.resetCloneDevice(slot2.clonePackageName)
        assertTrue(reset2.succeeded)
        assertEquals(InstallMode.SYSTEM_INSTALLER, reset2.installMode)
        assertEquals(DataClearMode.DEFERRED_SELF_WIPE, reset2.dataClearMode)
        assertNotEquals(oldProfile2.androidId, reset2.virtualDeviceProfile!!.androidId)
        assertNotEquals(oldProfile2.oaid, reset2.virtualDeviceProfile!!.oaid)

        // Booting the reset APK via StubRuntime wipes old login data and serves new ANDROID_ID & OAID
        val resetSlot2SeedJson = ZipFile(reset2.apkFile!!).use { zip ->
            zip.getInputStream(zip.getEntry("assets/ic_clone_seed.json")).bufferedReader(Charsets.UTF_8).readText()
        }
        val nextBoot = com.infinitecloner.core.runtime.StubRuntime.bootstrap(
            seedJson = resetSlot2SeedJson,
            privateStorageDir = slot2PrivateDir,
        ) { sourceRuntimeInfo } as com.infinitecloner.core.runtime.BootstrapDecision.LaunchSourceApp
        assertTrue("Non-Shizuku reset must self-wipe on first launch", nextBoot.performedSelfWipe)
        assertFalse("Old login file must be cleared after reset boot", slot2LoginFile.exists())
        assertEquals(reset2.virtualDeviceProfile, nextBoot.virtualDeviceProfile)
        assertEquals(
            com.infinitecloner.core.runtime.DeviceIdentifierDecision.SpoofString(reset2.virtualDeviceProfile!!.androidId),
            com.infinitecloner.core.runtime.StubRuntime.resolveSettingsCall("settings", "GET_secure", "android_id", nextBoot.virtualDeviceProfile),
        )

        // 3. Pending non-Shizuku reset survives a follow-up remark update before next launch (resetGeneration preserved)
        val postResetDataFile = File(slot2PrivateDir, "post_reset_login.dat").apply { writeText("before-second-reset") }
        val secondReset = fallbackOrchestrator.resetCloneDevice(slot2.clonePackageName)
        assertTrue(secondReset.succeeded)
        val remarkBeforeBoot = fallbackOrchestrator.updateCloneRemark(slot2.clonePackageName, "重置后新备注")
        assertTrue(remarkBeforeBoot.succeeded)
        assertEquals(secondReset.virtualDeviceProfile, remarkBeforeBoot.virtualDeviceProfile)

        val remarkBeforeBootSeedJson = ZipFile(remarkBeforeBoot.apkFile!!).use { zip ->
            zip.getInputStream(zip.getEntry("assets/ic_clone_seed.json")).bufferedReader(Charsets.UTF_8).readText()
        }
        val bootAfterResetAndRemark = com.infinitecloner.core.runtime.StubRuntime.bootstrap(
            seedJson = remarkBeforeBootSeedJson,
            privateStorageDir = slot2PrivateDir,
        ) { sourceRuntimeInfo } as com.infinitecloner.core.runtime.BootstrapDecision.LaunchSourceApp
        assertTrue("Deferred self-wipe must survive a remark edit before launch", bootAfterResetAndRemark.performedSelfWipe)
        assertFalse("Old data must still be wiped after reset + remark overlay", postResetDataFile.exists())
        assertEquals(secondReset.virtualDeviceProfile, bootAfterResetAndRemark.virtualDeviceProfile)

        // 4. Non-Shizuku remark update & device reset fail fast once when unknown-sources permission is missing
        val noPermGateway = FakeClonePlatformGateway(
            apps = gateway.listInstalledApps(),
            allowSystemInstalls = false,
        )
        val noPermOrchestrator = CloneOrchestrator(
            platformGateway = noPermGateway,
            storageDir = storageDir,
            stubTemplateApkProvider = { stubFixture },
        )
        val blockedRemark = noPermOrchestrator.updateCloneRemark(slot1.clonePackageName, "无权限备注")
        assertFalse(blockedRemark.succeeded)
        assertEquals(1, noPermGateway.openSettingsCallCount)
        assertTrue(noPermGateway.installRequests.isEmpty())

        val blockedReset = noPermOrchestrator.resetCloneDevice(slot1.clonePackageName)
        assertFalse(blockedReset.succeeded)
        assertEquals(2, noPermGateway.openSettingsCallCount)
        assertTrue(noPermGateway.installRequests.isEmpty())
    }

    @Test
    fun uninstallsSingleOrWholeSourceGroupWithShizukuSilentAndSmoothSystemFallback() {
        val ulearningApk = createDummyApk("uninst_ul.apk", entries = listOf("classes.dex", "lib/arm64-v8a/liba.so"))
        val viaApk = createDummyApk("uninst_via.apk", entries = listOf("classes.dex"))
        val stubFixture = loadStubTemplateFixture()

        val gateway = FakeClonePlatformGateway(
            apps = listOf(
                InstalledSourceApp(
                    packageName = "cn.ulearning.yxy",
                    displayName = "优学院",
                    versionName = "1.9.85",
                    versionCode = 100L,
                    baseApkPath = ulearningApk,
                ),
                InstalledSourceApp(
                    packageName = "mark.via",
                    displayName = "Via",
                    versionName = "6.8.0",
                    versionCode = 200L,
                    baseApkPath = viaApk,
                ),
            ),
            autoRegisterInstalledClones = true,
        )
        val shizuku = FakePrivilegedApkInstaller(
            currentStatus = ShizukuStatus.READY,
            onInstall = { apkFile, clonePkg ->
                gateway.registerInstalledApk(apkFile, clonePkg)
                InstallOutcome(succeeded = true, mode = InstallMode.SHIZUKU_SILENT)
            },
            onUninstall = { clonePkg ->
                gateway.removeInstalledApp(clonePkg)
                InstallOutcome(succeeded = true, mode = InstallMode.SHIZUKU_SILENT)
            },
        )
        val storageDir = tempFolder.newFolder("uninstall_storage")
        val shizukuOrchestrator = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = storageDir,
            stubTemplateApkProvider = { stubFixture },
            privilegedInstaller = shizuku,
        )

        val ul1 = shizukuOrchestrator.createClone("cn.ulearning.yxy", slotNumber = 1)
        val ul2 = shizukuOrchestrator.createClone("cn.ulearning.yxy", slotNumber = 2)
        val ul3 = shizukuOrchestrator.createClone("cn.ulearning.yxy", slotNumber = 3)
        val via1 = shizukuOrchestrator.createClone("mark.via", slotNumber = 1)
        val via2 = shizukuOrchestrator.createClone("mark.via", slotNumber = 2)

        // 1. Single uninstall via Shizuku silent mode removes only ul1 & cleans up cached APK
        val singleResult = shizukuOrchestrator.uninstallClone(ul1.clonePackageName)
        assertTrue(singleResult.succeeded)
        assertEquals(InstallMode.SHIZUKU_SILENT, singleResult.executionMode)
        assertEquals(1, singleResult.slotNumber)
        assertEquals(listOf(ul1.clonePackageName), shizuku.silentUninstallRequests)
        assertTrue(gateway.uninstallRequests.isEmpty())
        assertFalse("Cached APK for uninstalled clone should be cleaned up", ul1.apkFile.exists())

        // 2. Group batch uninstall for 优学院 via Shizuku silently removes remaining ul2 & ul3 without touching Via clones
        val progressEvents = mutableListOf<BatchLifecycleProgress>()
        val ulGroupUninstall = shizukuOrchestrator.uninstallClonesForSource(
            sourcePackageName = "cn.ulearning.yxy",
            onProgress = { progressEvents += it },
        )
        assertEquals("cn.ulearning.yxy", ulGroupUninstall.sourcePackageName)
        assertEquals(2, ulGroupUninstall.totalCount)
        assertEquals(2, ulGroupUninstall.succeededCount)
        assertEquals(0, ulGroupUninstall.failedCount)
        assertEquals(InstallMode.SHIZUKU_SILENT, ulGroupUninstall.executionModeUsed)
        assertFalse(ulGroupUninstall.fellBackToSystemUninstaller)
        assertEquals(listOf(ul2.clonePackageName, ul3.clonePackageName), ulGroupUninstall.items.map { it.clonePackageName })
        assertTrue(progressEvents.any { it.operation == BatchLifecycleOperation.UNINSTALL && it.stage == BatchLifecycleStage.COMPLETED_ITEM })
        assertEquals(listOf("mark.via"), shizukuOrchestrator.listInstalledCloneGroups().map { it.sourcePackageName })

        // 3. Mid-queue Shizuku drop during Via group batch uninstall smoothly falls back to system uninstaller
        var uninstallCalls = 0
        val flakyShizuku = FakePrivilegedApkInstaller(
            currentStatus = ShizukuStatus.READY,
            onUninstall = { clonePkg ->
                uninstallCalls++
                if (uninstallCalls == 1) {
                    gateway.removeInstalledApp(clonePkg)
                    InstallOutcome(succeeded = true, mode = InstallMode.SHIZUKU_SILENT)
                } else {
                    InstallOutcome(
                        succeeded = false,
                        mode = InstallMode.SHIZUKU_SILENT,
                        message = "Shizuku binder disconnected",
                        requiresFallback = true,
                    )
                }
            },
        )
        val midDropOrchestrator = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = storageDir,
            stubTemplateApkProvider = { stubFixture },
            privilegedInstaller = flakyShizuku,
        )
        val viaBatchUninstall = midDropOrchestrator.uninstallClonesForSource("mark.via")
        assertEquals(2, viaBatchUninstall.totalCount)
        assertEquals(2, viaBatchUninstall.succeededCount)
        assertEquals(InstallMode.SHIZUKU_SILENT, viaBatchUninstall.items[0].executionMode)
        assertEquals(InstallMode.SYSTEM_INSTALLER, viaBatchUninstall.items[1].executionMode)
        assertEquals(InstallMode.SYSTEM_INSTALLER, viaBatchUninstall.executionModeUsed)
        assertTrue(viaBatchUninstall.fellBackToSystemUninstaller)
        assertEquals(listOf(via2.clonePackageName), gateway.uninstallRequests)
        assertTrue(midDropOrchestrator.listInstalledCloneGroups().isEmpty())

        // 4. Non-Shizuku orchestrator routes uninstall directly to system uninstaller
        val via3 = shizukuOrchestrator.createClone("mark.via", slotNumber = 1)
        val fallbackOrchestrator = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = storageDir,
            stubTemplateApkProvider = { stubFixture },
            privilegedInstaller = FakePrivilegedApkInstaller(currentStatus = ShizukuStatus.NOT_INSTALLED),
        )
        val fallbackSingle = fallbackOrchestrator.uninstallClone(via3.clonePackageName)
        assertTrue(fallbackSingle.succeeded)
        assertEquals(InstallMode.SYSTEM_INSTALLER, fallbackSingle.executionMode)
        assertTrue(via3.clonePackageName in gateway.uninstallRequests)
    }

    @Test
    fun abortsRemainingSystemUninstallQueueImmediatelyUponUserCancelAndSummarizesCounts() {
        val ulearningApk = createDummyApk("cancel_uninst_ul.apk", entries = listOf("classes.dex", "lib/arm64-v8a/liba.so"))
        val stubFixture = loadStubTemplateFixture()

        val gateway = FakeClonePlatformGateway(
            apps = listOf(
                InstalledSourceApp(
                    packageName = "cn.ulearning.yxy",
                    displayName = "优学院",
                    versionName = "1.9.85",
                    versionCode = 100L,
                    baseApkPath = ulearningApk,
                ),
            ),
            autoRegisterInstalledClones = true,
            onSystemUninstall = { pkg ->
                if (pkg.endsWith(".s2")) {
                    InstallOutcome(
                        succeeded = false,
                        mode = InstallMode.SYSTEM_INSTALLER,
                        message = "用户已取消卸载",
                        cancelled = true,
                    )
                } else {
                    InstallOutcome(succeeded = true, mode = InstallMode.SYSTEM_INSTALLER)
                }
            },
        )
        val orchestrator = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = tempFolder.newFolder("cancel_uninstall_storage"),
            stubTemplateApkProvider = { stubFixture },
        )

        val c1 = orchestrator.createClone("cn.ulearning.yxy", slotNumber = 1)
        val c2 = orchestrator.createClone("cn.ulearning.yxy", slotNumber = 2)
        val c3 = orchestrator.createClone("cn.ulearning.yxy", slotNumber = 3)
        val c4 = orchestrator.createClone("cn.ulearning.yxy", slotNumber = 4)

        val progressEvents = mutableListOf<BatchLifecycleProgress>()
        val result = orchestrator.uninstallClonesForSource(
            sourcePackageName = "cn.ulearning.yxy",
            onProgress = { progressEvents += it },
        )

        assertTrue(result.cancelled)
        assertEquals(4, result.totalCount)
        assertEquals(1, result.succeededCount)
        assertEquals(1, result.failedCount)
        assertEquals(2, result.abortedCount)
        assertEquals(3, result.uncompletedCount)
        assertEquals(2, result.items.size)
        assertEquals(InstallMode.SYSTEM_INSTALLER, result.executionModeUsed)
        assertEquals(listOf(c1.clonePackageName, c2.clonePackageName), gateway.uninstallRequests)
        assertEquals(
            listOf(c2.clonePackageName, c3.clonePackageName, c4.clonePackageName),
            orchestrator.listInstalledCloneGroups().single().clones.map { it.clonePackageName },
        )
        assertTrue(progressEvents.none { it.clonePackageName == c3.clonePackageName || it.clonePackageName == c4.clonePackageName })
    }

    @Test
    fun abortsRemainingSystemBatchCreateAndOverlayUpgradeQueuesUponUserCancel() {
        val ulearningApk = createDummyApk("cancel_inst_ul.apk", entries = listOf("classes.dex", "lib/arm64-v8a/liba.so"))
        val stubFixture = loadStubTemplateFixture()

        var failSlot2Install = true
        val gateway = FakeClonePlatformGateway(
            apps = listOf(
                InstalledSourceApp(
                    packageName = "cn.ulearning.yxy",
                    displayName = "优学院",
                    versionName = "1.9.85",
                    versionCode = 100L,
                    baseApkPath = ulearningApk,
                ),
            ),
            autoRegisterInstalledClones = true,
            onSystemInstall = { _, clonePkg ->
                if (failSlot2Install && clonePkg.endsWith(".s2")) {
                    InstallOutcome(
                        succeeded = false,
                        mode = InstallMode.SYSTEM_INSTALLER,
                        message = "用户已取消安装",
                        cancelled = true,
                    )
                } else {
                    InstallOutcome(succeeded = true, mode = InstallMode.SYSTEM_INSTALLER)
                }
            },
        )
        val orchestrator = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = tempFolder.newFolder("cancel_batch_install_storage"),
            stubTemplateApkProvider = { stubFixture },
        )

        // 1. Batch creation: slot #1 succeeds, slot #2 cancelled -> slots #3 and #4 must NOT be built/dispatched
        val createBatch = orchestrator.createClonesBatch(
            BatchCloneRequest(sourcePackageName = "cn.ulearning.yxy", count = 4),
        )
        assertTrue(createBatch.cancelled)
        assertEquals(4, createBatch.requestedCount)
        assertEquals(1, createBatch.succeededCount)
        assertEquals(1, createBatch.failedCount)
        assertEquals(2, createBatch.abortedCount)
        assertEquals(3, createBatch.uncompletedCount)
        assertEquals(2, createBatch.items.size)
        assertEquals(listOf(1, 2), gateway.installRequests.map { if (it.second.endsWith(".s1")) 1 else 2 })

        // Create two more clones (#2, #3) without cancel so we have 3 installed clones for upgrade cancel test
        failSlot2Install = false
        orchestrator.createClone("cn.ulearning.yxy", slotNumber = 2)
        orchestrator.createClone("cn.ulearning.yxy", slotNumber = 3)
        gateway.installRequests.clear()

        // Bump source app permissions -> all 3 clones need overlay upgrade
        gateway.updateInstalledApp("cn.ulearning.yxy") {
            it.copy(
                versionName = "2.0.0",
                versionCode = 200L,
                requestedPermissions = it.requestedPermissions + "android.permission.CAMERA",
            )
        }
        failSlot2Install = true

        // 2. Overlay upgrade: clone #1 succeeds, clone #2 cancelled -> clone #3 must NOT be dispatched
        val upgradeBatch = orchestrator.upgradeClonesForSource("cn.ulearning.yxy")
        assertTrue(upgradeBatch.cancelled)
        assertEquals(3, upgradeBatch.totalCount)
        assertEquals(1, upgradeBatch.succeededCount)
        assertEquals(1, upgradeBatch.failedCount)
        assertEquals(1, upgradeBatch.abortedCount)
        assertEquals(2, upgradeBatch.uncompletedCount)
        assertEquals(2, upgradeBatch.items.size)
        assertEquals(2, gateway.installRequests.size)
        assertFalse(gateway.installRequests.any { it.second.endsWith(".s3") })
    }

    @Test
    fun abortsOnSystemCancelAfterShizukuMidQueueFallbackWhileShizukuSilentSkipsSingleFailures() {
        val ulearningApk = createDummyApk("shizuku_skip_ul.apk", entries = listOf("classes.dex", "lib/arm64-v8a/liba.so"))
        val stubFixture = loadStubTemplateFixture()

        val gateway = FakeClonePlatformGateway(
            apps = listOf(
                InstalledSourceApp(
                    packageName = "cn.ulearning.yxy",
                    displayName = "优学院",
                    versionName = "1.9.85",
                    versionCode = 100L,
                    baseApkPath = ulearningApk,
                ),
            ),
            autoRegisterInstalledClones = true,
            onSystemUninstall = { pkg ->
                if (pkg.endsWith(".s2")) {
                    InstallOutcome(
                        succeeded = false,
                        mode = InstallMode.SYSTEM_INSTALLER,
                        message = "用户已取消卸载",
                        cancelled = true,
                    )
                } else {
                    InstallOutcome(succeeded = true, mode = InstallMode.SYSTEM_INSTALLER)
                }
            },
        )

        // 1. Shizuku silent mode: single-package failures (requiresFallback = false) NEVER abort the batch across create, upgrade, and uninstall
        var failInstallSuffix = ".s2"
        val silentFlakyShizuku = FakePrivilegedApkInstaller(
            currentStatus = ShizukuStatus.READY,
            onInstall = { apkFile, clonePkg ->
                if (clonePkg.endsWith(failInstallSuffix)) {
                    InstallOutcome(
                        succeeded = false,
                        mode = InstallMode.SHIZUKU_SILENT,
                        message = "ERR:1:INSTALL_FAILED_INSUFFICIENT_STORAGE",
                        requiresFallback = false,
                    )
                } else {
                    gateway.registerInstalledApk(apkFile, clonePkg)
                    InstallOutcome(succeeded = true, mode = InstallMode.SHIZUKU_SILENT)
                }
            },
            onUninstall = { clonePkg ->
                if (clonePkg.endsWith(".s1")) {
                    InstallOutcome(
                        succeeded = false,
                        mode = InstallMode.SHIZUKU_SILENT,
                        message = "ERR:1:DELETE_FAILED_INTERNAL_ERROR",
                        requiresFallback = false,
                    )
                } else {
                    gateway.removeInstalledApp(clonePkg)
                    InstallOutcome(succeeded = true, mode = InstallMode.SHIZUKU_SILENT)
                }
            },
        )

        val storageDir = tempFolder.newFolder("shizuku_skip_storage")
        val shizukuOrchestrator = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = storageDir,
            stubTemplateApkProvider = { stubFixture },
            privilegedInstaller = silentFlakyShizuku,
        )

        val batchCreate = shizukuOrchestrator.createClonesBatch(
            BatchCloneRequest(sourcePackageName = "cn.ulearning.yxy", count = 3),
        )
        assertFalse(batchCreate.cancelled)
        assertEquals(3, batchCreate.items.size)
        assertEquals(2, batchCreate.succeededCount)
        assertEquals(1, batchCreate.failedCount)
        assertEquals(3, silentFlakyShizuku.silentInstallRequests.size)

        // Create slot #4 so installed clones are #1, #3, #4, then make #3 fail during upgrade while #1 and #4 succeed
        shizukuOrchestrator.createClone("cn.ulearning.yxy", slotNumber = 4)
        silentFlakyShizuku.silentInstallRequests.clear()
        failInstallSuffix = ".s3"

        val batchUpgrade = shizukuOrchestrator.upgradeClonesForSource("cn.ulearning.yxy")
        assertFalse(batchUpgrade.cancelled)
        assertEquals(3, batchUpgrade.items.size)
        assertEquals(2, batchUpgrade.succeededCount)
        assertEquals(1, batchUpgrade.failedCount)
        assertEquals(3, silentFlakyShizuku.silentInstallRequests.size)

        // Shizuku uninstall: #1 fails silently -> #3 and #4 must STILL be uninstalled!
        val batchUninstall = shizukuOrchestrator.uninstallClonesForSource("cn.ulearning.yxy")
        assertFalse(batchUninstall.cancelled)
        assertEquals(3, batchUninstall.items.size)
        assertEquals(2, batchUninstall.succeededCount)
        assertEquals(1, batchUninstall.failedCount)
        assertEquals(3, silentFlakyShizuku.silentUninstallRequests.size)
        assertEquals(listOf(1), orchestratorRemainingSlots(shizukuOrchestrator))

        // 2. Shizuku drops mid-uninstall -> falls back to system uninstaller -> user cancels item #2 -> item #3 aborted
        gateway.registerInstalledApk(
            shizukuOrchestrator.createClone("cn.ulearning.yxy", slotNumber = 2).apkFile,
            CloneOrchestrator.buildClonePackageName("cn.ulearning.yxy", 2),
        )
        gateway.registerInstalledApk(
            shizukuOrchestrator.createClone("cn.ulearning.yxy", slotNumber = 3).apkFile,
            CloneOrchestrator.buildClonePackageName("cn.ulearning.yxy", 3),
        )
        gateway.uninstallRequests.clear()

        var dropCalls = 0
        val droppingShizuku = FakePrivilegedApkInstaller(
            currentStatus = ShizukuStatus.READY,
            onUninstall = { clonePkg ->
                dropCalls++
                if (dropCalls == 1) {
                    gateway.removeInstalledApp(clonePkg)
                    InstallOutcome(succeeded = true, mode = InstallMode.SHIZUKU_SILENT)
                } else {
                    InstallOutcome(
                        succeeded = false,
                        mode = InstallMode.SHIZUKU_SILENT,
                        message = "Shizuku binder lost",
                        requiresFallback = true,
                    )
                }
            },
        )
        val midDropOrchestrator = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = storageDir,
            stubTemplateApkProvider = { stubFixture },
            privilegedInstaller = droppingShizuku,
        )

        val fallbackCancelResult = midDropOrchestrator.uninstallClonesForSource("cn.ulearning.yxy")
        assertTrue(fallbackCancelResult.cancelled)
        assertTrue(fallbackCancelResult.fellBackToSystemUninstaller)
        assertEquals(3, fallbackCancelResult.totalCount)
        assertEquals(1, fallbackCancelResult.succeededCount)
        assertEquals(1, fallbackCancelResult.failedCount)
        assertEquals(1, fallbackCancelResult.abortedCount)
        assertEquals(2, fallbackCancelResult.uncompletedCount)
        assertEquals(2, fallbackCancelResult.items.size)
        assertEquals(listOf(CloneOrchestrator.buildClonePackageName("cn.ulearning.yxy", 2)), gateway.uninstallRequests)
    }

    @Test
    fun propagatesCancellationFlagOnSingleRemarkResetAndUninstallOperations() {
        val ulearningApk = createDummyApk("single_cancel_ul.apk", entries = listOf("classes.dex"))
        val stubFixture = loadStubTemplateFixture()

        var cancelNextSystemOp = false
        val gateway = FakeClonePlatformGateway(
            apps = listOf(
                InstalledSourceApp(
                    packageName = "cn.ulearning.yxy",
                    displayName = "优学院",
                    versionName = "1.9.85",
                    versionCode = 100L,
                    baseApkPath = ulearningApk,
                ),
            ),
            autoRegisterInstalledClones = true,
            onSystemInstall = { _, _ ->
                if (cancelNextSystemOp) {
                    InstallOutcome(succeeded = false, mode = InstallMode.SYSTEM_INSTALLER, message = "用户已取消安装", cancelled = true)
                } else {
                    InstallOutcome(succeeded = true, mode = InstallMode.SYSTEM_INSTALLER)
                }
            },
            onSystemUninstall = { _ ->
                if (cancelNextSystemOp) {
                    InstallOutcome(succeeded = false, mode = InstallMode.SYSTEM_INSTALLER, message = "用户已取消卸载", cancelled = true)
                } else {
                    InstallOutcome(succeeded = true, mode = InstallMode.SYSTEM_INSTALLER)
                }
            },
        )
        val orchestrator = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = tempFolder.newFolder("single_cancel_storage"),
            stubTemplateApkProvider = { stubFixture },
        )

        val clone = orchestrator.createClone("cn.ulearning.yxy", slotNumber = 1)
        cancelNextSystemOp = true

        val remarkRes = orchestrator.updateCloneRemark(clone.clonePackageName, "新备注")
        assertFalse(remarkRes.succeeded)
        assertTrue(remarkRes.cancelled)

        val resetRes = orchestrator.resetCloneDevice(clone.clonePackageName)
        assertFalse(resetRes.succeeded)
        assertTrue(resetRes.cancelled)

        val uninstallRes = orchestrator.uninstallClone(clone.clonePackageName)
        assertFalse(uninstallRes.succeeded)
        assertTrue(uninstallRes.cancelled)
    }

    private fun orchestratorRemainingSlots(orchestrator: CloneOrchestrator): List<Int> =
        orchestrator.listInstalledCloneGroups().flatMap { grp -> grp.clones.map { it.slotNumber } }

    private fun loadStubTemplateFixture(): File {
        val stream = requireNotNull(
            javaClass.classLoader.getResourceAsStream("fixtures/stub-template-fixture.apk"),
        ) { "Missing test fixture fixtures/stub-template-fixture.apk" }
        val file = tempFolder.newFile("stub-template-fixture.apk")
        stream.use { input -> file.outputStream().use { input.copyTo(it) } }
        return file
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun findZipEntryDataOffset(apkFile: File, targetEntryName: String): Long {
        val bytes = apkFile.readBytes()
        // Locate End of Central Directory (PK\x05\x06)
        var eocdOffset = -1
        for (i in bytes.size - 22 downTo maxOf(0, bytes.size - 65557)) {
            if (bytes[i] == 0x50.toByte() && bytes[i + 1] == 0x4b.toByte() &&
                bytes[i + 2] == 0x05.toByte() && bytes[i + 3] == 0x06.toByte()
            ) {
                eocdOffset = i
                break
            }
        }
        require(eocdOffset >= 0) { "ZIP EOCD not found" }
        val buf = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val cdSize = buf.getInt(eocdOffset + 12)
        val cdOffset = buf.getInt(eocdOffset + 16)

        var pos = cdOffset
        val cdEnd = cdOffset + cdSize
        while (pos + 46 <= cdEnd) {
            require(buf.getInt(pos) == 0x02014b50) { "Invalid Central Directory header at $pos" }
            val nameLen = buf.getShort(pos + 28).toInt() and 0xFFFF
            val extraLen = buf.getShort(pos + 30).toInt() and 0xFFFF
            val commentLen = buf.getShort(pos + 32).toInt() and 0xFFFF
            val localHeaderOffset = buf.getInt(pos + 42).toLong() and 0xFFFFFFFFL
            val name = String(bytes, pos + 46, nameLen, Charsets.UTF_8)
            if (name == targetEntryName) {
                val lfh = localHeaderOffset.toInt()
                require(buf.getInt(lfh) == 0x04034b50) { "Invalid Local File Header at $lfh" }
                val lfhNameLen = buf.getShort(lfh + 26).toInt() and 0xFFFF
                val lfhExtraLen = buf.getShort(lfh + 28).toInt() and 0xFFFF
                return localHeaderOffset + 30L + lfhNameLen + lfhExtraLen
            }
            pos += 46 + nameLen + extraLen + commentLen
        }
        error("Entry $targetEntryName not found in ZIP Central Directory")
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

    private fun createSolidPngBytes(width: Int, height: Int, rgb: Int): ByteArray {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val argb = (0xFF shl 24) or (rgb and 0xFFFFFF)
        for (y in 0 until height) {
            for (x in 0 until width) {
                img.setRGB(x, y, argb)
            }
        }
        val out = ByteArrayOutputStream()
        ImageIO.write(img, "png", out)
        return out.toByteArray()
    }

    @Test
    fun exportsEncryptedSigningKeyBackupRestoresAfterManagerReinstallAndMatchesOriginalCertificateViaApksig() {
        val sourceApk = createDummyApk("ulearning_backup_test.apk", entries = listOf("classes.dex"))
        val stubFixture = loadStubTemplateFixture()
        val gateway = FakeClonePlatformGateway(
            apps = listOf(
                InstalledSourceApp(
                    packageName = "cn.ulearning.yxy",
                    displayName = "优学院",
                    versionName = "3.0.0",
                    versionCode = 300L,
                    baseApkPath = sourceApk,
                    requestedPermissions = listOf("android.permission.INTERNET"),
                ),
            ),
            autoRegisterInstalledClones = true,
        )

        val originalStorage = tempFolder.newFolder("manager_before_reinstall")
        val originalManager = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = originalStorage,
            stubTemplateApkProvider = { stubFixture },
        )

        val originalSummary = originalManager.signingKeySummary()
        assertEquals(originalManager.signingCertificateSha256(), originalSummary.sha256Fingerprint)
        assertTrue(
            "Formatted fingerprint must be colon-separated uppercase hex",
            originalSummary.formattedSha256Fingerprint.matches(Regex("^([0-9A-F]{2}:){31}[0-9A-F]{2}$")),
        )
        assertTrue(originalSummary.subjectDn.contains("InfiniteCloner"))
        assertTrue(originalSummary.notAfterEpochMs > originalSummary.notBeforeEpochMs)

        // Blank or too-short passphrase must be rejected with clear Chinese message
        val emptyExport = originalManager.exportSigningKeyBackup("")
        assertFalse(emptyExport.succeeded)
        assertEquals(SigningKeyBackupError.EMPTY_PASSPHRASE, emptyExport.errorCode)
        assertTrue(emptyExport.errorMessage!!.contains("口令"))

        val weakExport = originalManager.exportSigningKeyBackup("123")
        assertFalse(weakExport.succeeded)
        assertEquals(SigningKeyBackupError.WEAK_PASSPHRASE, weakExport.errorCode)
        assertTrue(weakExport.errorMessage!!.contains("4"))

        // Create original clone APK signed with Manager A's device key
        val originalClone = originalManager.createClone(sourcePackageName = "cn.ulearning.yxy", slotNumber = 1)
        val originalVerify = ApkVerifier.Builder(originalClone.apkFile)
            .setMinCheckedPlatformVersion(24)
            .setMaxCheckedPlatformVersion(35)
            .build()
            .verify()
        assertTrue("Original clone APK must verify: ${originalVerify.errors}", originalVerify.isVerified)
        val originalCert = originalVerify.signerCertificates.single()

        // Export encrypted backup
        val exportResult = originalManager.exportSigningKeyBackup("CampusBackup#2026")
        assertTrue("Export must succeed: ${exportResult.errorMessage}", exportResult.succeeded)
        val backupBytes = requireNotNull(exportResult.backupBytes)
        assertEquals(originalSummary.sha256Fingerprint, exportResult.sha256Fingerprint)
        assertTrue(exportResult.suggestedFileName!!.endsWith(".ickb"))
        assertFalse(
            "Encrypted backup must not contain raw certificate bytes in plaintext",
            backupBytes.decodeToString().contains(originalSummary.sha256Fingerprint),
        )

        // Simulate reinstalling manager on clean private storage -> generates a different random key
        val reinstalledStorage = tempFolder.newFolder("manager_after_reinstall")
        val reinstalledManager = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = reinstalledStorage,
            stubTemplateApkProvider = { stubFixture },
        )
        val mainActivitySiblingInstance = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = reinstalledStorage,
            stubTemplateApkProvider = { stubFixture },
        )
        val freshKeyBeforeImport = reinstalledManager.signingCertificateSha256()
        assertEquals(freshKeyBeforeImport, mainActivitySiblingInstance.signingCertificateSha256())
        assertNotEquals(originalSummary.sha256Fingerprint, freshKeyBeforeImport)

        // Import backed-up key into reinstalled manager
        val importResult = reinstalledManager.importSigningKeyBackup(backupBytes, "CampusBackup#2026")
        assertTrue("Import must succeed: ${importResult.errorMessage}", importResult.succeeded)
        assertEquals(freshKeyBeforeImport, importResult.previousSha256Fingerprint)
        assertEquals(originalSummary.sha256Fingerprint, importResult.activeSha256Fingerprint)
        assertTrue(importResult.keyChanged)
        assertEquals(originalSummary.sha256Fingerprint, reinstalledManager.signingCertificateSha256())
        assertEquals(
            "Other in-process CloneOrchestrator instances (e.g. MainActivity) must immediately observe restored key",
            originalSummary.sha256Fingerprint,
            mainActivitySiblingInstance.signingCertificateSha256(),
        )

        // Persists across subsequent cold restarts of reinstalled manager
        val restartedManager = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = reinstalledStorage,
            stubTemplateApkProvider = { stubFixture },
        )
        assertEquals(originalSummary.sha256Fingerprint, restartedManager.signingCertificateSha256())

        // Rebuilding existing clone (e.g., lossless remark update) uses exact same signing cert under apksig Android 15
        val rebuiltClone = restartedManager.updateCloneRemark(
            clonePackageName = originalClone.clonePackageName,
            newRemark = "重装恢复后无损改名",
        )
        assertTrue("Rebuilt clone update must succeed: ${rebuiltClone.errorMessage}", rebuiltClone.succeeded)
        val rebuiltApk = requireNotNull(rebuiltClone.apkFile)
        val rebuiltVerify = ApkVerifier.Builder(rebuiltApk)
            .setMinCheckedPlatformVersion(24)
            .setMaxCheckedPlatformVersion(35)
            .build()
            .verify()
        assertTrue("Rebuilt APK must pass Android 15 apksig verification: ${rebuiltVerify.errors}", rebuiltVerify.isVerified)
        assertTrue(rebuiltVerify.isVerifiedUsingV2Scheme)
        assertTrue(rebuiltVerify.isVerifiedUsingV3Scheme)
        val rebuiltCert = rebuiltVerify.signerCertificates.single()
        assertArrayEquals(
            "Restored signing key must produce byte-for-byte identical signing certificate for lossless overlay install",
            originalCert.encoded,
            rebuiltCert.encoded,
        )
        assertEquals(originalSummary.sha256Fingerprint, sha256Hex(rebuiltCert.encoded))
    }

    @Test
    fun rejectsCorruptedBackupFilesAndWrongPassphraseWithoutOverwritingActiveSigningKey() {
        val sourceApk = createDummyApk("sport_guard_test.apk", entries = listOf("classes.dex"))
        val stubFixture = loadStubTemplateFixture()
        val gateway = FakeClonePlatformGateway(
            apps = listOf(
                InstalledSourceApp(
                    packageName = "com.zjwh.android_wh_physicalfitness",
                    displayName = "运动世界",
                    versionName = "4.0.0",
                    versionCode = 400L,
                    baseApkPath = sourceApk,
                ),
            ),
        )

        val storageA = tempFolder.newFolder("manager_active_key")
        val storageB = tempFolder.newFolder("manager_other_backup")
        val activeManager = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = storageA,
            stubTemplateApkProvider = { stubFixture },
        )
        val otherManager = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = storageB,
            stubTemplateApkProvider = { stubFixture },
        )

        val activeFingerprint = activeManager.signingCertificateSha256()
        val beforeClone = activeManager.createClone("com.zjwh.android_wh_physicalfitness", slotNumber = 1)
        val beforeCertEncoded = ApkVerifier.Builder(beforeClone.apkFile)
            .setMinCheckedPlatformVersion(24)
            .setMaxCheckedPlatformVersion(35)
            .build()
            .verify()
            .signerCertificates
            .single()
            .encoded

        val otherBackupBytes = requireNotNull(otherManager.exportSigningKeyBackup("CorrectPass!99").backupBytes)

        // 1. Blank passphrase
        val blankPassRes = activeManager.importSigningKeyBackup(otherBackupBytes, "   ")
        assertFalse(blankPassRes.succeeded)
        assertEquals(SigningKeyBackupError.EMPTY_PASSPHRASE, blankPassRes.errorCode)
        assertEquals(activeFingerprint, blankPassRes.activeSha256Fingerprint)
        assertTrue(blankPassRes.errorMessage!!.contains("口令"))

        // 2. Wrong passphrase
        val wrongPassRes = activeManager.importSigningKeyBackup(otherBackupBytes, "WrongPass!00")
        assertFalse(wrongPassRes.succeeded)
        assertEquals(SigningKeyBackupError.WRONG_PASSPHRASE_OR_CORRUPTED, wrongPassRes.errorCode)
        assertEquals(activeFingerprint, wrongPassRes.activeSha256Fingerprint)
        assertTrue(wrongPassRes.errorMessage!!.contains("口令错误"))

        // 3. Empty / random non-backup file
        val garbageRes = activeManager.importSigningKeyBackup("plain text not a key backup".toByteArray(), "CorrectPass!99")
        assertFalse(garbageRes.succeeded)
        assertEquals(SigningKeyBackupError.INVALID_FORMAT, garbageRes.errorCode)
        assertEquals(activeFingerprint, garbageRes.activeSha256Fingerprint)
        assertTrue(garbageRes.errorMessage!!.contains("无效"))

        // 4. Truncated backup file
        val truncatedRes = activeManager.importSigningKeyBackup(otherBackupBytes.copyOf(24), "CorrectPass!99")
        assertFalse(truncatedRes.succeeded)
        assertEquals(SigningKeyBackupError.INVALID_FORMAT, truncatedRes.errorCode)
        assertEquals(activeFingerprint, truncatedRes.activeSha256Fingerprint)

        // 5. Tampered ciphertext (flip last byte)
        val tamperedCipher = otherBackupBytes.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte() }
        val tamperedCipherRes = activeManager.importSigningKeyBackup(tamperedCipher, "CorrectPass!99")
        assertFalse(tamperedCipherRes.succeeded)
        assertEquals(SigningKeyBackupError.WRONG_PASSPHRASE_OR_CORRUPTED, tamperedCipherRes.errorCode)
        assertEquals(activeFingerprint, tamperedCipherRes.activeSha256Fingerprint)

        // 6. Tampered header salt/AAD byte
        val tamperedHeader = otherBackupBytes.copyOf().also { it[15] = (it[15].toInt() xor 0x80).toByte() }
        val tamperedHeaderRes = activeManager.importSigningKeyBackup(tamperedHeader, "CorrectPass!99")
        assertFalse(tamperedHeaderRes.succeeded)
        assertEquals(SigningKeyBackupError.WRONG_PASSPHRASE_OR_CORRUPTED, tamperedHeaderRes.errorCode)
        assertEquals(activeFingerprint, tamperedHeaderRes.activeSha256Fingerprint)

        // Active signing key on disk and in memory must remain 100% intact
        assertEquals(activeFingerprint, activeManager.signingCertificateSha256())
        val reopenedManager = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = storageA,
            stubTemplateApkProvider = { stubFixture },
        )
        assertEquals(activeFingerprint, reopenedManager.signingCertificateSha256())
        val afterClone = reopenedManager.createClone("com.zjwh.android_wh_physicalfitness", slotNumber = 2)
        val afterVerify = ApkVerifier.Builder(afterClone.apkFile)
            .setMinCheckedPlatformVersion(24)
            .setMaxCheckedPlatformVersion(35)
            .build()
            .verify()
        assertTrue(afterVerify.isVerified)
        assertArrayEquals(beforeCertEncoded, afterVerify.signerCertificates.single().encoded)
    }

    @Test
    fun collectsSanitizedCrashDiagnosticsAndKeyCompatibilityWithoutLeakingSecrets() {
        val sourceApk = createDummyApk("ulearning_diag.apk", entries = listOf("classes.dex"))
        val stubFixture = loadStubTemplateFixture()
        val gateway = FakeClonePlatformGateway(
            apps = listOf(
                InstalledSourceApp(
                    packageName = "cn.ulearning.yxy",
                    displayName = "优学院",
                    versionName = "3.2.0",
                    versionCode = 320L,
                    baseApkPath = sourceApk,
                ),
            ),
            autoRegisterInstalledClones = true,
        )

        val manager = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = tempFolder.newFolder("diag_manager"),
            stubTemplateApkProvider = { stubFixture },
        )
        val otherManager = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = tempFolder.newFolder("diag_other_manager"),
            stubTemplateApkProvider = { stubFixture },
        )

        val matchingClone = manager.createClone("cn.ulearning.yxy", slotNumber = 1, remark = "主号")
        val mismatchedClone = otherManager.createClone("cn.ulearning.yxy", slotNumber = 2, remark = "旧签名分身")

        gateway.setCloneCrashLog(
            clonePackageName = matchingClone.clonePackageName,
            payload = CloneCrashLogPayload(
                rawSummary = """
                    === InfiniteCloner Crash Summary ===
                    exception=java.lang.UnsatisfiedLinkError: dlopen failed for libijm.so
                    debug={"account":"student007","password":"TopSecretLogin#8","accessToken":"tok_live_secret_777"}
                    password="QuotedPwd888" token='SingleTok999'
                    Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ1c2VyIn0.sig12345678
                    user=13800138000 email=student@univ.edu.cn oaid=deadbeef00112233deadbeef00112233
                """.trimIndent(),
                recordedAtEpochMs = 1_760_000_000_000L,
            ),
        )
        gateway.setCloneCrashLog(
            clonePackageName = mismatchedClone.clonePackageName,
            payload = CloneCrashLogPayload(status = CloneCrashReadStatus.LEGACY_UPGRADE_REQUIRED),
        )

        val compat = manager.inspectSigningKeyCompatibility()
        assertEquals(2, compat.totalInstalledClones)
        assertEquals(1, compat.matchingSignatureCloneCount)
        assertEquals(listOf(mismatchedClone.clonePackageName), compat.mismatchedSignatureClonePackages)

        val report = manager.collectDiagnosticsReport(
            environment = DiagnosticEnvironmentInfo(
                appVersionName = "1.0.0",
                appVersionCode = 1L,
                androidRelease = "15",
                androidSdkInt = 35,
                deviceManufacturer = "vivo",
                deviceModel = "V2408A",
                supportedAbis = listOf("arm64-v8a"),
                isOriginOsDevice = true,
            ),
            nowEpochMs = 1_760_000_123_000L,
        )

        assertEquals(2, report.totalInstalledClones)
        assertEquals(1, report.matchingSignatureCloneCount)
        assertEquals(1, report.mismatchedSignatureCloneCount)
        assertEquals(1, report.crashCount)

        val diag1 = report.cloneDiagnostics.single { it.clonePackageName == matchingClone.clonePackageName }
        assertEquals(true, diag1.signatureMatchesManager)
        assertEquals(CloneCrashReadStatus.CRASH_FOUND, diag1.crashReadStatus)
        assertNotNull(diag1.sanitizedCrashSummary)
        assertEquals(1_760_000_000_000L, diag1.crashRecordedAtEpochMs)

        val diag2 = report.cloneDiagnostics.single { it.clonePackageName == mismatchedClone.clonePackageName }
        assertEquals(false, diag2.signatureMatchesManager)
        assertEquals(CloneCrashReadStatus.LEGACY_UPGRADE_REQUIRED, diag2.crashReadStatus)
        assertEquals(null, diag2.sanitizedCrashSummary)

        val text = report.copyableSanitizedText
        assertTrue("Report must contain Android version", text.contains("Android 15") && text.contains("API 35"))
        assertTrue("Report must contain device model & ABI", text.contains("vivo") && text.contains("V2408A") && text.contains("arm64-v8a"))
        assertTrue("Report must contain signing key short digest", text.contains(manager.signingKeySummary().shortFingerprint))
        assertTrue("Report must contain clone exception summary", text.contains("UnsatisfiedLinkError"))
        assertTrue("Report must flag mismatched signature clones", text.contains(mismatchedClone.clonePackageName))
        assertTrue("Report must identify legacy clones needing overlay upgrade for crash read", text.contains("旧版分身"))

        assertFalse("Must redact JSON account", text.contains("student007"))
        assertFalse("Must redact password", text.contains("TopSecretLogin#8"))
        assertFalse("Must redact quoted password", text.contains("QuotedPwd888"))
        assertFalse("Must redact single-quoted token", text.contains("SingleTok999"))
        assertFalse("Must redact accessToken", text.contains("tok_live_secret_777"))
        assertFalse("Must redact JWT", text.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertFalse("Must redact phone", text.contains("13800138000"))
        assertFalse("Must redact email", text.contains("student@univ.edu.cn"))
        assertFalse("Must redact OAID", text.contains("deadbeef00112233deadbeef00112233"))
    }

    @Test
    fun loadsWorkspaceSnapshotIntoCacheWithMetadataAndServesColdStartFromCacheWithoutScanning() {
        val sourceApk = createDummyApk("cached_via.apk", entries = listOf("classes.dex"))
        val stubFixture = loadStubTemplateFixture()
        val storageDir = tempFolder.newFolder("workspace_cache_storage")
        val cache = FakeWorkspaceSnapshotCache()

        val initialGateway = FakeClonePlatformGateway(
            apps = listOf(
                InstalledSourceApp(
                    packageName = "mark.via",
                    displayName = "Via",
                    versionName = "6.8.0",
                    versionCode = 20251024L,
                    baseApkPath = sourceApk,
                    lastUpdateTimeMs = 1_760_100_000_111L,
                ),
            ),
            autoRegisterInstalledClones = true,
        )
        val firstSession = CloneOrchestrator(
            platformGateway = initialGateway,
            storageDir = storageDir,
            stubTemplateApkProvider = { stubFixture },
            workspaceCache = cache,
        )

        assertEquals(null, firstSession.loadCachedWorkspaceSnapshot())
        firstSession.createClone(sourcePackageName = "mark.via", slotNumber = 1)
        initialGateway.updateInstalledApp(CloneOrchestrator.buildClonePackageName("mark.via", 1)) { clone ->
            clone.copy(versionCode = 7L, lastUpdateTimeMs = 1_760_200_000_222L)
        }

        val scannedSnapshot = firstSession.loadWorkspaceSnapshot()
        assertEquals(1, cache.replaceCount)
        val cachedSource = scannedSnapshot.sourceApps.single { it.packageName == "mark.via" }
        assertEquals(20251024L, cachedSource.versionCode)
        assertEquals(1_760_100_000_111L, cachedSource.lastUpdateTimeMs)
        val cachedGroup = scannedSnapshot.cloneGroups.single()
        assertEquals(1_760_100_000_111L, cachedGroup.sourceLastUpdateTimeMs)
        val cachedClone = cachedGroup.clones.single()
        assertEquals(7L, cachedClone.cloneVersionCode)
        assertEquals(1_760_200_000_222L, cachedClone.lastUpdateTimeMs)

        // Subsequent cold start with a fresh orchestrator reads cached snapshot without scanning installed apps
        val coldGateway = FakeClonePlatformGateway(apps = emptyList())
        val coldStartSession = CloneOrchestrator(
            platformGateway = coldGateway,
            storageDir = storageDir,
            stubTemplateApkProvider = { stubFixture },
            workspaceCache = cache,
        )
        val cachedSnapshot = coldStartSession.loadCachedWorkspaceSnapshot()
        assertEquals(scannedSnapshot, cachedSnapshot)
        assertEquals(0, coldGateway.listInstalledAppsCallCount)
    }

    @Test
    fun fallsBackCleanlyWhenWorkspaceCacheThrowsOrSigningKeyChanges() {
        val sourceApk = createDummyApk("fallback_via.apk", entries = listOf("classes.dex"))
        val stubFixture = loadStubTemplateFixture()
        val gateway = FakeClonePlatformGateway(
            apps = listOf(
                InstalledSourceApp(
                    packageName = "mark.via",
                    displayName = "Via",
                    versionName = "6.8.0",
                    versionCode = 20251024L,
                    baseApkPath = sourceApk,
                ),
            ),
        )
        val cache = FakeWorkspaceSnapshotCache()

        val backupSource = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = tempFolder.newFolder("backup_source_storage"),
            stubTemplateApkProvider = { stubFixture },
        )
        val backupBytes = requireNotNull(backupSource.exportSigningKeyBackup("CacheKey#2026").backupBytes)

        val storageDir = tempFolder.newFolder("fallback_storage")
        val orchestrator = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = storageDir,
            stubTemplateApkProvider = { stubFixture },
            workspaceCache = cache,
        )

        val liveSnapshot = orchestrator.loadWorkspaceSnapshot()
        assertEquals(1, cache.replaceCount)

        // Read failure falls back to null and clears corrupt cache
        cache.throwOnRead = true
        assertEquals(null, orchestrator.loadCachedWorkspaceSnapshot())
        assertEquals(1, cache.clearCount)
        cache.throwOnRead = false

        // Write failure does not break live scan return
        cache.throwOnWrite = true
        assertEquals(liveSnapshot, orchestrator.loadWorkspaceSnapshot())
        cache.throwOnWrite = false

        // Importing a different signing key clears cache
        cache.replaceSnapshot(liveSnapshot)
        val importRes = orchestrator.importSigningKeyBackup(backupBytes, "CacheKey#2026")
        assertTrue(importRes.succeeded)
        assertTrue(importRes.keyChanged)
        assertEquals(2, cache.clearCount)
        assertEquals(null, cache.stored)

        // Even if stale snapshot with previous signing fingerprint remained in cache, loadCachedWorkspaceSnapshot rejects it
        cache.stored = liveSnapshot
        assertEquals(null, orchestrator.loadCachedWorkspaceSnapshot())
        assertEquals(3, cache.clearCount)
    }

    @Test
    fun checksSinglePackageInstallationThroughPlatformGatewayWithoutFullScan() {
        val sourceApk = createDummyApk("single_check.apk", entries = listOf("classes.dex"))
        val stubFixture = loadStubTemplateFixture()
        val gateway = FakeClonePlatformGateway(
            apps = listOf(
                InstalledSourceApp(
                    packageName = "mark.via",
                    displayName = "Via",
                    versionName = "6.8.0",
                    versionCode = 1L,
                    baseApkPath = sourceApk,
                ),
            ),
        )
        val orchestrator = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = tempFolder.newFolder("single_check_storage"),
            stubTemplateApkProvider = { stubFixture },
        )

        assertTrue(orchestrator.isPackageInstalled("mark.via"))
        assertFalse(orchestrator.isPackageInstalled("com.external.uninstalled"))
        assertEquals(listOf("mark.via", "com.external.uninstalled"), gateway.packageCheckQueries)
        assertEquals(0, gateway.listInstalledAppsCallCount)
    }

    @Test
    fun syncWorkspaceIncrementallySkipsDetailReadsUnpackAndCacheWritesWhenFingerprintsMatch() {
        val sourceApk = createDummyApk("unchanged_via.apk", entries = listOf("classes.dex", "lib/arm64-v8a/liba.so"))
        val stubFixture = loadStubTemplateFixture()
        val storageDir = tempFolder.newFolder("sync_unchanged_storage")
        val cache = FakeWorkspaceSnapshotCache()

        val initialGateway = FakeClonePlatformGateway(
            apps = listOf(
                InstalledSourceApp(
                    packageName = "mark.via",
                    displayName = "Via",
                    versionName = "6.8.0",
                    versionCode = 20251024L,
                    baseApkPath = sourceApk,
                    lastUpdateTimeMs = 1_760_100_000_111L,
                ),
            ),
            autoRegisterInstalledClones = true,
        )
        val warmSession = CloneOrchestrator(
            platformGateway = initialGateway,
            storageDir = storageDir,
            stubTemplateApkProvider = { stubFixture },
            workspaceCache = cache,
        )
        warmSession.createClone("mark.via", slotNumber = 1)
        val clonePkg = CloneOrchestrator.buildClonePackageName("mark.via", 1)
        initialGateway.updateInstalledApp(clonePkg) {
            it.copy(versionCode = 3L, lastUpdateTimeMs = 1_760_100_555_222L)
        }
        val expectedSnapshot = warmSession.loadWorkspaceSnapshot()
        assertEquals(1, cache.replaceCount)

        // New cold-start orchestrator with identical fingerprints (even with invalid APK paths so any unpack would fail)
        val unchangedGateway = FakeClonePlatformGateway(
            apps = listOf(
                InstalledSourceApp(
                    packageName = "mark.via",
                    displayName = "Via",
                    versionName = "6.8.0",
                    versionCode = 20251024L,
                    baseApkPath = File(storageDir, "must_not_read_source.apk").apply { writeText("corrupt") },
                    lastUpdateTimeMs = 1_760_100_000_111L,
                ),
                InstalledSourceApp(
                    packageName = clonePkg,
                    displayName = "Via #1",
                    versionName = "1.0.0",
                    versionCode = 3L,
                    baseApkPath = File(storageDir, "must_not_read_clone.apk").apply { writeText("corrupt") },
                    lastUpdateTimeMs = 1_760_100_555_222L,
                ),
            ),
        )
        val coldSession = CloneOrchestrator(
            platformGateway = unchangedGateway,
            storageDir = storageDir,
            stubTemplateApkProvider = { stubFixture },
            workspaceCache = cache,
        )

        val syncResult = coldSession.syncWorkspaceIncrementally()

        assertEquals(WorkspaceSyncOutcomeKind.UNCHANGED, syncResult.outcome)
        assertEquals(expectedSnapshot, syncResult.snapshot)
        assertEquals(0, syncResult.changedPackageCount)
        assertEquals(0, syncResult.removedPackageCount)
        assertEquals(1, unchangedGateway.listPackageFingerprintsCallCount)
        assertEquals(0, unchangedGateway.listInstalledAppsCallCount)
        assertTrue(unchangedGateway.selectivePackageQueries.isEmpty())
        assertEquals(1, cache.replaceCount)
        assertTrue(cache.appliedDeltas.isEmpty())
    }

    @Test
    fun syncWorkspaceIncrementallyHandlesExternalInstallUpgradeAndUninstallForSourcesAndClones() {
        val viaApk = createDummyApk("inc_via.apk", entries = listOf("classes.dex", "lib/arm64-v8a/libvia.so"))
        val ulearningV1Apk = createDummyApk("inc_ul_v1.apk", entries = listOf("classes.dex", "lib/arm64-v8a/libul.so"))
        val ulearningV2Apk = createDummyApk("inc_ul_v2.apk", entries = listOf("classes.dex", "lib/arm64-v8a/libul2.so"))
        val newThirdPartyApk = createDummyApk("inc_new32.apk", entries = listOf("classes.dex", "lib/armeabi-v7a/libold.so"))
        val stubFixture = loadStubTemplateFixture()
        val storageDir = tempFolder.newFolder("sync_inc_storage")
        val cache = FakeWorkspaceSnapshotCache()

        val gateway = FakeClonePlatformGateway(
            apps = listOf(
                InstalledSourceApp(
                    packageName = "mark.via",
                    displayName = "Via",
                    versionName = "6.8.0",
                    versionCode = 100L,
                    baseApkPath = viaApk,
                    requestedPermissions = listOf("android.permission.INTERNET"),
                    lastUpdateTimeMs = 1_000L,
                ),
                InstalledSourceApp(
                    packageName = "cn.ulearning.yxy",
                    displayName = "优学院",
                    versionName = "1.9.85",
                    versionCode = 100L,
                    baseApkPath = ulearningV1Apk,
                    requestedPermissions = listOf("android.permission.INTERNET"),
                    lastUpdateTimeMs = 2_000L,
                ),
            ),
            autoRegisterInstalledClones = true,
        )
        val session = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = storageDir,
            stubTemplateApkProvider = { stubFixture },
            workspaceCache = cache,
        )
        // Cache miss triggers FULL_REBUILT once
        val initialSync = session.syncWorkspaceIncrementally()
        assertEquals(WorkspaceSyncOutcomeKind.FULL_REBUILT, initialSync.outcome)
        assertEquals(1, cache.replaceCount)

        // Create clones for BOTH Via and Ulearning and persist live snapshot
        session.createClone("mark.via", slotNumber = 1)
        session.createClone("cn.ulearning.yxy", slotNumber = 1)
        val viaClonePkg = CloneOrchestrator.buildClonePackageName("mark.via", 1)
        val ulClonePkg = CloneOrchestrator.buildClonePackageName("cn.ulearning.yxy", 1)
        gateway.updateInstalledApp(viaClonePkg) { it.copy(versionCode = 1L, lastUpdateTimeMs = 3_000L) }
        gateway.updateInstalledApp(ulClonePkg) { it.copy(versionCode = 1L, lastUpdateTimeMs = 4_000L) }
        session.loadWorkspaceSnapshot()
        assertEquals(2, cache.replaceCount)

        // Corrupt unchanged Via APK + clone APKs on disk to prove incremental sync NEVER unpacks unchanged APKs
        val corruptApk = File(storageDir, "must_not_unpack.apk").apply { writeText("not-a-zip") }
        gateway.updateInstalledApp("mark.via") { it.copy(baseApkPath = corruptApk) }
        gateway.updateInstalledApp(viaClonePkg) { it.copy(baseApkPath = corruptApk) }
        gateway.updateInstalledApp(ulClonePkg) { it.copy(baseApkPath = corruptApk) }

        gateway.listInstalledAppsCallCount = 0
        gateway.selectivePackageQueries.clear()
        cache.appliedDeltas.clear()

        // 1. External install of a new 32-bit-only source app + external upgrade of Ulearning adding CAMERA & mic FGS
        gateway.installedApps += InstalledSourceApp(
            packageName = "com.external.legacy32",
            displayName = "旧版应用",
            versionName = "1.0.0",
            versionCode = 10L,
            baseApkPath = newThirdPartyApk,
            lastUpdateTimeMs = 5_000L,
        )
        gateway.updateInstalledApp("cn.ulearning.yxy") {
            it.copy(
                versionName = "2.0.0",
                versionCode = 200L,
                baseApkPath = ulearningV2Apk,
                requestedPermissions = listOf("android.permission.INTERNET", "android.permission.CAMERA"),
                foregroundServiceTypes = 0x00000080,
                lastUpdateTimeMs = 6_000L,
            )
        }

        val afterInstallAndUpgrade = session.syncWorkspaceIncrementally()
        assertEquals(WorkspaceSyncOutcomeKind.INCREMENTAL_UPDATED, afterInstallAndUpgrade.outcome)
        assertEquals(0, gateway.listInstalledAppsCallCount)
        assertEquals(
            listOf(setOf("com.external.legacy32", "cn.ulearning.yxy")),
            gateway.selectivePackageQueries,
        )
        assertEquals(2, cache.replaceCount)
        assertEquals(1, cache.appliedDeltas.size)

        val delta1 = cache.appliedDeltas.single()
        assertEquals(setOf("com.external.legacy32", "cn.ulearning.yxy"), delta1.upsertedSourceApps.map { it.packageName }.toSet())
        assertTrue(delta1.removedSourcePackages.isEmpty())
        assertEquals(setOf("cn.ulearning.yxy"), delta1.upsertedCloneGroups.map { it.sourcePackageName }.toSet())

        val legacyItem = afterInstallAndUpgrade.snapshot.sourceApps.single { it.packageName == "com.external.legacy32" }
        assertEquals(AbiCompatibility.INCOMPATIBLE_32BIT_ONLY, legacyItem.abiCompatibility)
        assertEquals(false, legacyItem.canCreateClone)

        val ulGroup = afterInstallAndUpgrade.snapshot.cloneGroups.single { it.sourcePackageName == "cn.ulearning.yxy" }
        assertEquals("2.0.0", ulGroup.sourceVersionName)
        assertEquals(200L, ulGroup.sourceVersionCode)
        assertTrue(ulGroup.needsOverlayUpgrade)
        assertEquals(1, ulGroup.pendingUpgradeCount)
        assertEquals(CloneVersionSyncStatus.NEEDS_OVERLAY_UPGRADE, ulGroup.clones.single().syncStatus)
        assertTrue("android.permission.CAMERA" in ulGroup.clones.single().addedPermissions)

        // 2. External uninstall of third-party source app + external uninstall of Via's clone (zero detail/APK reads)
        gateway.selectivePackageQueries.clear()
        cache.appliedDeltas.clear()
        gateway.removeInstalledApp("com.external.legacy32")
        gateway.removeInstalledApp(viaClonePkg)

        val afterUninstall = session.syncWorkspaceIncrementally()
        assertEquals(WorkspaceSyncOutcomeKind.INCREMENTAL_UPDATED, afterUninstall.outcome)
        assertEquals(0, gateway.listInstalledAppsCallCount)
        assertTrue(gateway.selectivePackageQueries.isEmpty())
        assertTrue(afterUninstall.snapshot.sourceApps.none { it.packageName == "com.external.legacy32" })
        assertEquals(0, afterUninstall.snapshot.sourceApps.single { it.packageName == "mark.via" }.installedCloneCount)
        assertTrue(afterUninstall.snapshot.cloneGroups.none { it.sourcePackageName == "mark.via" })

        val delta2 = cache.appliedDeltas.single()
        assertEquals(setOf("com.external.legacy32"), delta2.removedSourcePackages)
        assertEquals(setOf("mark.via"), delta2.upsertedSourceApps.map { it.packageName }.toSet())
        assertEquals(setOf("mark.via"), delta2.removedCloneGroupPackages)
        assertEquals(setOf(viaClonePkg), delta2.removedClonePackages)

        // 3. External uninstall of Ulearning source app while its clone stays installed -> SOURCE_MISSING, then reinstall -> NEEDS_OVERLAY_UPGRADE
        gateway.selectivePackageQueries.clear()
        cache.appliedDeltas.clear()
        gateway.removeInstalledApp("cn.ulearning.yxy")

        val afterSourceMissing = session.syncWorkspaceIncrementally()
        assertEquals(WorkspaceSyncOutcomeKind.INCREMENTAL_UPDATED, afterSourceMissing.outcome)
        assertTrue(gateway.selectivePackageQueries.isEmpty())
        val missingGroup = afterSourceMissing.snapshot.cloneGroups.single { it.sourcePackageName == "cn.ulearning.yxy" }
        assertEquals(false, missingGroup.isSourceInstalled)
        assertEquals(false, missingGroup.needsOverlayUpgrade)
        assertEquals(CloneVersionSyncStatus.SOURCE_MISSING, missingGroup.clones.single().syncStatus)

        // Reinstall Ulearning externally -> automatically restored to NEEDS_OVERLAY_UPGRADE
        gateway.installedApps += InstalledSourceApp(
            packageName = "cn.ulearning.yxy",
            displayName = "优学院",
            versionName = "2.0.0",
            versionCode = 200L,
            baseApkPath = ulearningV2Apk,
            requestedPermissions = listOf("android.permission.INTERNET", "android.permission.CAMERA"),
            foregroundServiceTypes = 0x00000080,
            lastUpdateTimeMs = 7_000L,
        )
        val afterReinstall = session.syncWorkspaceIncrementally()
        assertEquals(WorkspaceSyncOutcomeKind.INCREMENTAL_UPDATED, afterReinstall.outcome)
        val restoredGroup = afterReinstall.snapshot.cloneGroups.single { it.sourcePackageName == "cn.ulearning.yxy" }
        assertEquals(true, restoredGroup.isSourceInstalled)
        assertEquals(true, restoredGroup.needsOverlayUpgrade)
        assertEquals(CloneVersionSyncStatus.NEEDS_OVERLAY_UPGRADE, restoredGroup.clones.single().syncStatus)
        assertEquals(1, afterReinstall.snapshot.sourceApps.single { it.packageName == "cn.ulearning.yxy" }.installedCloneCount)
    }

    @Test
    fun syncWorkspaceIncrementallyHandlesExternalCloneInstallUpgradeAndAutoHotSyncedMinorSourceUpdate() {
        val viaV1Apk = createDummyApk("clone_inc_via1.apk", entries = listOf("classes.dex", "lib/arm64-v8a/libvia.so"))
        val viaV2Apk = createDummyApk("clone_inc_via2.apk", entries = listOf("classes.dex", "lib/arm64-v8a/libvia2.so"))
        val stubFixture = loadStubTemplateFixture()
        val storageDir = tempFolder.newFolder("sync_clone_inc_storage")
        val cache = FakeWorkspaceSnapshotCache()

        val gateway = FakeClonePlatformGateway(
            apps = listOf(
                InstalledSourceApp(
                    packageName = "mark.via",
                    displayName = "Via",
                    versionName = "6.8.0",
                    versionCode = 100L,
                    baseApkPath = viaV1Apk,
                    requestedPermissions = listOf("android.permission.INTERNET"),
                    lastUpdateTimeMs = 1_000L,
                ),
            ),
            autoRegisterInstalledClones = true,
        )
        val helperOrchestrator = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = tempFolder.newFolder("sync_clone_helper"),
            stubTemplateApkProvider = { stubFixture },
        )
        val clone1Pkg = CloneOrchestrator.buildClonePackageName("mark.via", 1)
        val builtClone1 = helperOrchestrator.createClone("mark.via", slotNumber = 1, remark = "主号")

        // Remove clone1 before warm snapshot so warm cache starts with 0 clones
        gateway.removeInstalledApp(clone1Pkg)
        val orchestrator = CloneOrchestrator(
            platformGateway = gateway,
            storageDir = storageDir,
            stubTemplateApkProvider = { stubFixture },
            workspaceCache = cache,
        )
        orchestrator.loadWorkspaceSnapshot()

        // Make Via's APK unreadable for ZipFile so any unexpected ABI inspection of unchanged source would fail
        val corruptApk = File(storageDir, "unchanged_via_corrupt.apk").apply { writeText("corrupt") }
        gateway.updateInstalledApp("mark.via") { it.copy(baseApkPath = corruptApk) }
        gateway.registerInstalledApk(builtClone1.apkFile, clone1Pkg)
        gateway.updateInstalledApp(clone1Pkg) { it.copy(versionCode = 2L, lastUpdateTimeMs = 2_500L) }
        gateway.selectivePackageQueries.clear()
        cache.appliedDeltas.clear()

        // 1. External clone install detected -> reads new clone APK seed + its source details (no ABI unpack of Via)
        val afterCloneAdded = orchestrator.syncWorkspaceIncrementally()
        assertEquals(WorkspaceSyncOutcomeKind.INCREMENTAL_UPDATED, afterCloneAdded.outcome)
        assertEquals(listOf(setOf(clone1Pkg), setOf("mark.via")), gateway.selectivePackageQueries)
        assertEquals(1, afterCloneAdded.snapshot.sourceApps.single { it.packageName == "mark.via" }.installedCloneCount)
        val cloneGroup = afterCloneAdded.snapshot.cloneGroups.single()
        assertEquals(CloneVersionSyncStatus.SYNCED, cloneGroup.clones.single().syncStatus)
        assertEquals("主号", cloneGroup.clones.single().displayName)

        // 2. Minor source upgrade without new permissions -> AUTO_HOT_SYNCED
        gateway.selectivePackageQueries.clear()
        gateway.updateInstalledApp("mark.via") {
            it.copy(
                versionName = "6.8.1",
                versionCode = 101L,
                baseApkPath = viaV2Apk,
                lastUpdateTimeMs = 3_000L,
            )
        }
        val afterMinorUpgrade = orchestrator.syncWorkspaceIncrementally()
        assertEquals(WorkspaceSyncOutcomeKind.INCREMENTAL_UPDATED, afterMinorUpgrade.outcome)
        assertEquals(listOf(setOf("mark.via")), gateway.selectivePackageQueries)
        val hotGroup = afterMinorUpgrade.snapshot.cloneGroups.single()
        assertEquals("6.8.1", hotGroup.sourceVersionName)
        assertEquals(false, hotGroup.needsOverlayUpgrade)
        assertEquals(true, hotGroup.hasVersionUpdate)
        assertEquals(CloneVersionSyncStatus.AUTO_HOT_SYNCED, hotGroup.clones.single().syncStatus)
    }

    private fun readLauncherIconPngFromApk(apkFile: File): ByteArray {
        ZipFile(apkFile).use { zip ->
            val iconEntry = zip.entries().toList().single { it.name.startsWith("res/") && it.name.endsWith(".png") }
            return zip.getInputStream(iconEntry).use { it.readBytes() }
        }
    }

    private class FakeClonePlatformGateway(
        apps: List<InstalledSourceApp>,
        private val icons: Map<String, ByteArray> = emptyMap(),
        private val allowSystemInstalls: Boolean = true,
        private val autoRegisterInstalledClones: Boolean = false,
        private val onSystemInstall: ((File, String) -> InstallOutcome)? = null,
        private val onSystemUninstall: ((String) -> InstallOutcome)? = null,
    ) : ClonePlatformGateway {
        val installedApps = apps.toMutableList()
        private val cloneCrashLogs = mutableMapOf<String, CloneCrashLogPayload>()
        val installRequests = mutableListOf<Pair<File, String>>()
        val uninstallRequests = mutableListOf<String>()
        val launchedPackages = mutableListOf<String>()
        val keepAliveSettingsPackages = mutableListOf<String>()
        var openSettingsCallCount: Int = 0
        var listInstalledAppsCallCount: Int = 0
        var listPackageFingerprintsCallCount: Int = 0
        val selectivePackageQueries = mutableListOf<Set<String>>()
        val packageCheckQueries = mutableListOf<String>()

        override fun listInstalledApps(): List<InstalledSourceApp> {
            listInstalledAppsCallCount++
            return installedApps.toList()
        }

        override fun listPackageFingerprints(): List<InstalledPackageFingerprint> {
            listPackageFingerprintsCallCount++
            return installedApps.map {
                InstalledPackageFingerprint(
                    packageName = it.packageName,
                    versionCode = it.versionCode,
                    lastUpdateTimeMs = it.lastUpdateTimeMs,
                )
            }
        }

        override fun loadInstalledAppsByPackageNames(packageNames: Set<String>): List<InstalledSourceApp> {
            selectivePackageQueries += packageNames.toSet()
            if (packageNames.isEmpty()) return emptyList()
            return installedApps.filter { it.packageName in packageNames }
        }

        override fun isPackageInstalled(packageName: String): Boolean {
            packageCheckQueries += packageName
            return installedApps.any { it.packageName == packageName }
        }

        override fun requestInstallApk(apkFile: File, clonePackageName: String): Boolean =
            requestInstallApkOutcome(apkFile, clonePackageName).succeeded

        override fun requestInstallApkOutcome(apkFile: File, clonePackageName: String): InstallOutcome {
            installRequests += apkFile to clonePackageName
            if (!allowSystemInstalls) {
                return InstallOutcome(
                    succeeded = false,
                    mode = InstallMode.SYSTEM_INSTALLER,
                    message = "请先授予「安装未知应用」权限",
                )
            }
            val outcome = onSystemInstall?.invoke(apkFile, clonePackageName)
                ?: InstallOutcome(succeeded = true, mode = InstallMode.SYSTEM_INSTALLER)
            if (outcome.succeeded && autoRegisterInstalledClones) {
                registerInstalledApk(apkFile, clonePackageName)
            }
            return outcome
        }

        override fun requestUninstallPackage(packageName: String): Boolean =
            requestUninstallPackageOutcome(packageName).succeeded

        override fun requestUninstallPackageOutcome(packageName: String): InstallOutcome {
            uninstallRequests += packageName
            val outcome = onSystemUninstall?.invoke(packageName)
                ?: InstallOutcome(succeeded = true, mode = InstallMode.SYSTEM_INSTALLER)
            if (outcome.succeeded) {
                installedApps.removeAll { it.packageName == packageName }
            }
            return outcome
        }

        override fun launchPackage(packageName: String): Boolean {
            launchedPackages += packageName
            return installedApps.any { it.packageName == packageName }
        }

        override fun openKeepAliveSettings(packageName: String): Boolean {
            keepAliveSettingsPackages += packageName
            return installedApps.any { it.packageName == packageName }
        }

        override fun loadAppIconPng(packageName: String): ByteArray? = icons[packageName]

        override fun canRequestSystemInstalls(): Boolean = allowSystemInstalls

        override fun openInstallPermissionSettings() {
            openSettingsCallCount++
        }

        override fun readCloneCrashSummary(clonePackageName: String): CloneCrashLogPayload? =
            cloneCrashLogs[clonePackageName]

        fun setCloneCrashLog(clonePackageName: String, payload: CloneCrashLogPayload?) {
            if (payload == null) {
                cloneCrashLogs.remove(clonePackageName)
            } else {
                cloneCrashLogs[clonePackageName] = payload
            }
        }

        fun registerInstalledApk(apkFile: File, clonePackageName: String) {
            val decoded = ZipFile(apkFile).use { zip ->
                BinaryManifestInspector.inspect(zip.getInputStream(zip.getEntry("AndroidManifest.xml")).readBytes())
            }
            val certSha256 = runCatching {
                val verified = ApkVerifier.Builder(apkFile)
                    .setMinCheckedPlatformVersion(24)
                    .setMaxCheckedPlatformVersion(35)
                    .build()
                    .verify()
                verified.signerCertificates.firstOrNull()?.encoded?.let { bytes ->
                    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                }
            }.getOrNull()
            val fgsMask = decoded.services.fold(0) { acc, svc -> acc or svc.foregroundServiceType }
            val persistedCopy = File(apkFile.parentFile, "${clonePackageName}.installed.apk")
            apkFile.copyTo(persistedCopy, overwrite = true)
            installedApps.removeAll { it.packageName == clonePackageName }
            installedApps += InstalledSourceApp(
                packageName = clonePackageName,
                displayName = decoded.applicationLabel ?: clonePackageName,
                versionName = "1.0.0",
                versionCode = 1L,
                baseApkPath = persistedCopy,
                requestedPermissions = decoded.usesPermissions,
                foregroundServiceTypes = fgsMask,
                isSystemApp = false,
                signingCertificateSha256 = certSha256,
            )
        }

        fun updateInstalledApp(packageName: String, transform: (InstalledSourceApp) -> InstalledSourceApp) {
            val idx = installedApps.indexOfFirst { it.packageName == packageName }
            require(idx >= 0) { "App not found in fake gateway: $packageName" }
            installedApps[idx] = transform(installedApps[idx])
        }

        fun removeInstalledApp(packageName: String) {
            installedApps.removeAll { it.packageName == packageName }
        }
    }

    private class FakePrivilegedApkInstaller(
        private val currentStatus: ShizukuStatus,
        private val onInstall: (File, String) -> InstallOutcome = { _, _ ->
            InstallOutcome(succeeded = true, mode = InstallMode.SHIZUKU_SILENT)
        },
        private val onUninstall: (String) -> InstallOutcome = { _ ->
            InstallOutcome(succeeded = true, mode = InstallMode.SHIZUKU_SILENT)
        },
        private val onClearData: (String) -> InstallOutcome = { _ ->
            InstallOutcome(succeeded = true, mode = InstallMode.SHIZUKU_SILENT)
        },
    ) : PrivilegedApkInstaller {
        val silentInstallRequests = mutableListOf<Pair<File, String>>()
        val silentUninstallRequests = mutableListOf<String>()
        val clearedPackages = mutableListOf<String>()

        override fun status(): ShizukuStatus = currentStatus

        override fun installSilently(apkFile: File, clonePackageName: String): InstallOutcome {
            silentInstallRequests += apkFile to clonePackageName
            return onInstall(apkFile, clonePackageName)
        }

        override fun uninstallSilently(packageName: String): InstallOutcome {
            silentUninstallRequests += packageName
            return onUninstall(packageName)
        }

        override fun clearAppDataSilently(packageName: String): InstallOutcome {
            clearedPackages += packageName
            return onClearData(packageName)
        }
    }

    private class FakeWorkspaceSnapshotCache : WorkspaceSnapshotCache {
        var stored: ManagerWorkspaceSnapshot? = null
        var replaceCount: Int = 0
        var clearCount: Int = 0
        val appliedDeltas = mutableListOf<WorkspaceCacheDelta>()
        var throwOnRead: Boolean = false
        var throwOnWrite: Boolean = false

        override fun readSnapshot(): ManagerWorkspaceSnapshot? {
            if (throwOnRead) error("simulated db read corruption")
            return stored
        }

        override fun replaceSnapshot(snapshot: ManagerWorkspaceSnapshot) {
            if (throwOnWrite) error("simulated db write error")
            replaceCount++
            stored = snapshot
        }

        override fun applyDelta(delta: WorkspaceCacheDelta, fallbackSnapshot: ManagerWorkspaceSnapshot) {
            if (throwOnWrite) error("simulated db delta write error")
            appliedDeltas += delta
            stored = fallbackSnapshot
        }

        override fun clear() {
            clearCount++
            stored = null
        }
    }
}
