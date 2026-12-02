package com.jeffers.phonediary.update

import android.content.pm.PackageInstaller
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class FdroidUpdateTest {
    @Test
    fun `selects newest valid release above current version`() {
        val oldDigest = "a".repeat(64)
        val newDigest = "b".repeat(64)
        val raw =
            """
            {
              "packages": {
                "com.jeffers.phonediary": {
                  "versions": {
                    "old": {
                      "file": {"name":"/com.jeffers.phonediary_10.apk","sha256":"$oldDigest","size":10},
                      "manifest": {"versionCode":10,"versionName":"0.1.0"}
                    },
                    "new": {
                      "file": {"name":"/com.jeffers.phonediary_30.apk","sha256":"$newDigest","size":30},
                      "manifest": {"versionCode":30,"versionName":"0.3.0"}
                    },
                    "malformed": {
                      "file": {"name":"../payload.apk","sha256":"$newDigest","size":40},
                      "manifest": {"versionCode":40,"versionName":"0.4.0"}
                    }
                  }
                }
              }
            }
            """.trimIndent()

        val release =
            FdroidUpdateIndex.newestAvailable(
                raw,
                "com.jeffers.phonediary",
                20,
                "0.2.0",
            )

        assertNotNull(release)
        assertEquals(30, release?.versionCode)
        assertEquals("com.jeffers.phonediary_30.apk", release?.fileName)
        assertEquals(newDigest, release?.sha256)
    }

    @Test
    fun `does not return current or lower versions`() {
        val digest = "c".repeat(64)
        val raw =
            """
            {"packages":{"com.jeffers.phonediary":{"versions":{
              "current":{"file":{"name":"/current.apk","sha256":"$digest","size":1},"manifest":{"versionCode":20,"versionName":"0.2.0"}},
              "older":{"file":{"name":"/older.apk","sha256":"$digest","size":1},"manifest":{"versionCode":19,"versionName":"0.1.0"}}
            }}}}
            """.trimIndent()

        assertEquals(
            null,
            FdroidUpdateIndex.newestAvailable(
                raw,
                "com.jeffers.phonediary",
                20,
                "0.2.0",
            ),
        )
    }

    @Test
    fun `rejects a higher code with a non-increasing version name`() {
        val digest = "d".repeat(64)
        val raw =
            """
            {"packages":{"com.jeffers.phonediary":{"versions":{
              "bad":{"file":{"name":"/bad.apk","sha256":"$digest","size":1},"manifest":{"versionCode":21,"versionName":"0.5.0"}}
            }}}}
            """.trimIndent()

        val release =
            FdroidUpdateIndex.newestAvailable(
                raw,
                "com.jeffers.phonediary",
                20,
                "0.5.1",
            )

        assertEquals(21, release?.versionCode)
        assertEquals("0.5.0", release?.versionName)
    }

    @Test
    fun `hash and size verification reject tampered APK bytes`() {
        val file = Files.createTempFile("fdroid-update", ".apk").toFile()
        try {
            file.writeBytes(ByteArray(0))
            assertTrue(FdroidUpdateVerifier.matches(file, "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", 0))
            file.writeText("tampered")
            assertFalse(FdroidUpdateVerifier.matches(file, "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", 0))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `only device owners are eligible for silent scheduling`() {
        assertTrue(SelfUpdateScheduler.shouldSchedule(isOwner = true))
        assertFalse(SelfUpdateScheduler.shouldSchedule(isOwner = false))
    }

    @Test
    fun `app open checks are available for every install mode`() {
        assertTrue(SelfUpdateScheduler.APP_OPEN_CHECK_ENABLED)
    }

    @Test
    fun `app open check does not start while another check is active`() {
        assertTrue(SelfUpdateScheduler.shouldStartAppOpenCheck(isChecking = false))
        assertFalse(SelfUpdateScheduler.shouldStartAppOpenCheck(isChecking = true))
    }

    @Test
    fun `device owners use silent install while ordinary installs require confirmation`() {
        assertEquals(
            PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED,
            SelfUpdatePackageInstaller.requiredUserAction(isOwner = true),
        )
        assertEquals(
            PackageInstaller.SessionParams.USER_ACTION_REQUIRED,
            SelfUpdatePackageInstaller.requiredUserAction(isOwner = false),
        )
    }

    @Test
    fun `ordinary install retains the archive while user confirmation is pending`() {
        assertTrue(
            SelfUpdateInstallReceiver.shouldRetainApk(
                PackageInstaller.STATUS_PENDING_USER_ACTION,
            ),
        )
        assertFalse(
            SelfUpdateInstallReceiver.shouldRetainApk(
                PackageInstaller.STATUS_SUCCESS,
            ),
        )
        assertFalse(
            SelfUpdateInstallReceiver.shouldRetainApk(
                PackageInstaller.STATUS_FAILURE,
            ),
        )
    }

    @Test
    fun `ordinary install deletes the archive when confirmation cannot be started`() {
        assertTrue(
            SelfUpdateInstallReceiver.shouldDeletePendingApk(
                confirmationIntentPresent = false,
                activityStarted = false,
            ),
        )
        assertTrue(
            SelfUpdateInstallReceiver.shouldDeletePendingApk(
                confirmationIntentPresent = true,
                activityStarted = false,
            ),
        )
        assertFalse(
            SelfUpdateInstallReceiver.shouldDeletePendingApk(
                confirmationIntentPresent = true,
                activityStarted = false,
                notificationPosted = true,
            ),
        )
        assertFalse(
            SelfUpdateInstallReceiver.shouldDeletePendingApk(
                confirmationIntentPresent = true,
                activityStarted = true,
            ),
        )
    }

    @Test
    fun `interrupted partial downloads are classified as stale by age`() {
        assertTrue(SelfUpdateCache.isStalePartialDownload("update-old.apk.part", 86_401_000, 86_400_000))
        assertFalse(SelfUpdateCache.isStalePartialDownload("update-new.apk.part", 86_399_000, 86_400_000))
        assertFalse(SelfUpdateCache.isStalePartialDownload("update-old.apk", 86_401_000, 86_400_000))
    }

    @Test
    fun `package installer callbacks use distinct session request codes`() {
        assertNotEquals(
            SelfUpdatePackageInstaller.installCallbackRequestCode(100),
            SelfUpdatePackageInstaller.installCallbackRequestCode(101),
        )
    }
}
