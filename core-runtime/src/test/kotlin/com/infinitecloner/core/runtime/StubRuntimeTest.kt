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
}
