package com.jeffers.phonediary.update

import android.content.pm.PackageInstaller
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.URL
import java.nio.file.Files

class DeviceOwnerAutoUpdateTest {
    @Test
    fun `verifiedApkFile ends with apk extension required by Android PackageManager`() {
        val dir = Files.createTempDirectory("pd-upd-test").toFile()
        try {
            val first = SelfUpdateCache.verifiedApkFile(dir, 2026120102)
            val second = SelfUpdateCache.verifiedApkFile(dir, 2026120102)
            assertTrue(first.name.endsWith(".apk"))
            assertTrue(first.name.startsWith("update-2026120102-"))
            // Two attempts at one version must not share a path: a shared name is how the file
            // that was hashed and the file that was copied become different files (R9-UP-02).
            assertTrue(first.name != second.name)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `download files are restricted to owner read and write permissions`() {
        val file = Files.createTempFile("pd-upd-private", ".apk.part").toFile()
        try {
            SelfUpdateRepository.restrictToOwner(file)
            assertEquals(
                setOf(
                    java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                ),
                Files.getPosixFilePermissions(file.toPath()),
            )
        } finally {
            file.delete()
        }
    }

    @Test
    fun `update policy accepts only the pinned repository and curated package`() {
        val policy =
            com.jeffers.phonediary.data.ManagedDevicePolicy(
                autoUpdate = true,
                updateRepositoryUrl = "https://fdroid.freyajeffers.rocks/repo/",
                curatedUpdatePackages = setOf("com.jeffers.phonediary"),
            )
        assertEquals(
            "https://fdroid.freyajeffers.rocks/repo/",
            SelfUpdatePolicy.repositoryBaseUrl(policy),
        )
        assertTrue(SelfUpdatePolicy.allowsPackage(policy, "com.jeffers.phonediary"))
        assertFalse(SelfUpdatePolicy.allowsPackage(policy, "com.jeffers.pantrycraft"))

        val curatedOnlyPolicy = policy.copy(curatedUpdatePackages = setOf("com.jeffers.pantrycraft"))
        assertTrue(SelfUpdatePolicy.allowsPackage(curatedOnlyPolicy, "com.jeffers.phonediary"))
        assertTrue(SelfUpdatePolicy.allowsPackage(curatedOnlyPolicy, "com.jeffers.pantrycraft"))
        assertEquals(
            linkedSetOf("com.jeffers.phonediary", "com.jeffers.pantrycraft"),
            SelfUpdatePolicy.packages(curatedOnlyPolicy),
        )
        assertTrue(UpdateInstallPolicy.managedPolicyAllows(curatedOnlyPolicy, "com.jeffers.phonediary"))
        assertFalse(
            UpdateInstallPolicy.managedPolicyAllows(
                curatedOnlyPolicy.copy(autoUpdate = false),
                "com.jeffers.phonediary",
            ),
        )
        assertNull(
            SelfUpdatePolicy.repositoryBaseUrl(
                policy.copy(updateRepositoryUrl = "https://evil.example/repo/"),
            ),
        )
    }

    @Test
    fun `promoteVerifiedApk renames part file to apk and removes part file`() {
        val dir = Files.createTempDirectory("pd-upd-promote").toFile()
        try {
            val part = File(dir, "update-123.apk.part").apply { writeText("apk-bytes") }
            val target = SelfUpdateCache.verifiedApkFile(dir, 2026120102)
            val promoted = SelfUpdateCache.promoteVerifiedApk(part, target)
            assertEquals(target, promoted)
            assertTrue(promoted.isFile)
            assertFalse(part.exists())
            assertEquals("apk-bytes", promoted.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `resolveSafeRedirect allows same-host HTTPS and blocks downgrades or foreign hosts`() {
        val base = URL("https://fdroid.freyajeffers.rocks/repo/index-v2.json")
        val sameHost = SelfUpdateRepository.resolveSafeRedirect(base, "/repo/v2/index-v2.json")
        assertNotNull(sameHost)
        assertEquals("https://fdroid.freyajeffers.rocks/repo/v2/index-v2.json", sameHost.toString())

        assertNull(SelfUpdateRepository.resolveSafeRedirect(base, "http://fdroid.freyajeffers.rocks/repo/a.apk"))
        assertNull(SelfUpdateRepository.resolveSafeRedirect(base, "https://fdroid.freyajeffers.rocks:8443/repo/a.apk"))
        assertNull(SelfUpdateRepository.resolveSafeRedirect(base, "https://evil.example.com/a.apk"))
        assertNull(SelfUpdateRepository.resolveSafeRedirect(base, ""))
        assertNull(SelfUpdateRepository.resolveSafeRedirect(base, null))
    }

    @Test
    fun `shouldPromptOnAppOpen is false on Device Owner installs`() {
        assertFalse(SelfUpdateScheduler.shouldPromptOnAppOpen(isOwner = true, isChecking = false))
        assertFalse(SelfUpdateScheduler.shouldPromptOnAppOpen(isOwner = true, isChecking = true))
        assertTrue(SelfUpdateScheduler.shouldPromptOnAppOpen(isOwner = false, isChecking = false))
        assertFalse(SelfUpdateScheduler.shouldPromptOnAppOpen(isOwner = false, isChecking = true))
    }

    @Test
    fun `install receiver formats failure status and retains APK only on pending user action`() {
        assertTrue(SelfUpdateInstallReceiver.shouldRetainApk(PackageInstaller.STATUS_PENDING_USER_ACTION))
        assertFalse(SelfUpdateInstallReceiver.shouldRetainApk(PackageInstaller.STATUS_FAILURE))
        assertFalse(SelfUpdateInstallReceiver.shouldRetainApk(PackageInstaller.STATUS_SUCCESS))

        val withMsg =
            SelfUpdateInstallReceiver.formatFailureMessage(
                PackageInstaller.STATUS_FAILURE_STORAGE,
                "INSTALL_FAILED_INSUFFICIENT_STORAGE",
            )
        assertTrue(withMsg.contains("INSTALL_FAILED_INSUFFICIENT_STORAGE"))

        val withoutMsg = SelfUpdateInstallReceiver.formatFailureMessage(PackageInstaller.STATUS_FAILURE, "   ")
        assertFalse(withoutMsg.endsWith(":"))
    }
}
