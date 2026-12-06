package com.infinitecloner.core.clone

import com.android.apksig.ApkVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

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

    private class FakeClonePlatformGateway(
        private val apps: List<InstalledSourceApp>,
    ) : ClonePlatformGateway {
        val installRequests = mutableListOf<Pair<File, String>>()

        override fun listInstalledApps(): List<InstalledSourceApp> = apps

        override fun requestInstallApk(apkFile: File, clonePackageName: String): Boolean {
            installRequests += apkFile to clonePackageName
            return true
        }
    }
}
