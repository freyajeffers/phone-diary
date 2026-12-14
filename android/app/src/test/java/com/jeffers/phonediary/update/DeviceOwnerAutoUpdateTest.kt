package com.jeffers.phonediary.update

import android.content.pm.PackageInstaller
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DeviceOwnerAutoUpdateTest {
    @Test
    fun `a staged archive is named after the digest that was verified`() {
        val dir = Files.createTempDirectory("pd-upd-test").toFile()
        try {
            val digest = "9F86D081884C7D659A2FEAA0C55AD015A3BF4F1B2B0B822CD15D6C15B0F00A08"
            val first = SelfUpdateCache.verifiedApkFile(dir, digest)
            val second = SelfUpdateCache.verifiedApkFile(dir, digest.lowercase())
            assertTrue(first.name.endsWith(".apk"))
            assertEquals(
                "the same archive is the same file, whatever case the digest arrived in",
                first,
                second,
            )
            // Different bytes are a different file, so a half-finished download for one
            // version can never be staged as another's archive (R12-AN-04).
            assertTrue(first.name != SelfUpdateCache.verifiedApkFile(dir, digest.reversed()).name)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a versionCode is not an identity, so the directory carries the package too`() {
        // F-Droid versionCodes are YYYYMMDDNN across the whole repository: two apps published
        // on the same day collide on the number alone (R12-AN-04).
        val base = File("/tmp/pd-updates")
        val ours = SelfUpdateCache.updateDirectory(base, "com.jeffers.phonediary", 2026120102)
        val theirs = SelfUpdateCache.updateDirectory(base, "com.example.other", 2026120102)
        assertTrue(ours.path != theirs.path)
        assertEquals("/tmp/pd-updates/com.jeffers.phonediary/2026120102", ours.path)
    }

    @Test
    fun `a package name cannot climb out of the update tree`() {
        val escaped = SelfUpdateCache.updateDirectory(File("/tmp/pd-updates"), "../../etc", 2026120102)
        assertEquals("/tmp/pd-updates/unknown/2026120102", escaped.path)
        val blank = SelfUpdateCache.updateDirectory(File("/tmp/pd-updates"), "", 1)
        assertEquals("/tmp/pd-updates/unknown/1", blank.path)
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
            val part = File(dir, "partial-8291.apk.part").apply { writeText("apk-bytes") }
            val target = SelfUpdateCache.verifiedApkFile(dir, "3a94e1f0c2b4d8a7c1d2e3f4a5b6c7d8")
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
    fun `no redirect is followed, even within the repository host`() {
        // R12-AN-05: a redirect is a different URL answering the question, and following one
        // means the archive arrives from an address this build never named.
        for (status in listOf(301, 302, 303, 307, 308)) {
            val verdict = SelfUpdateTransport.verdict(status, "application/json", SelfUpdateTransport.INDEX_TYPES)
            assertTrue("HTTP $status must be refused: $verdict", verdict is SelfUpdateTransport.Verdict.Refuse)
        }
    }

    @Test
    fun `only a plain 200 with the expected type is read`() {
        fun verdict(
            status: Int,
            type: String?,
        ) = SelfUpdateTransport.verdict(status, type, SelfUpdateTransport.APK_TYPES)

        assertEquals(SelfUpdateTransport.Verdict.Accept, verdict(200, "application/vnd.android.package-archive"))
        assertEquals(SelfUpdateTransport.Verdict.Accept, verdict(200, "application/octet-stream"))
        // A range is not the archive, and an empty body is not one either.
        assertTrue(verdict(206, "application/vnd.android.package-archive") is SelfUpdateTransport.Verdict.Refuse)
        assertTrue(verdict(204, null) is SelfUpdateTransport.Verdict.Refuse)
        // A 200 that is an error page is the case a later hash check would misreport.
        assertTrue(verdict(200, "text/html") is SelfUpdateTransport.Verdict.Refuse)
        assertTrue(verdict(200, null) is SelfUpdateTransport.Verdict.Refuse)
        assertTrue(verdict(404, "application/json") is SelfUpdateTransport.Verdict.Refuse)
    }

    @Test
    fun `a content type with parameters is read as its media type`() {
        assertEquals(
            SelfUpdateTransport.Verdict.Accept,
            SelfUpdateTransport.verdict(200, "application/json; charset=utf-8", SelfUpdateTransport.INDEX_TYPES),
        )
        assertEquals(
            SelfUpdateTransport.Verdict.Accept,
            SelfUpdateTransport.verdict(200, " Application/JSON ", SelfUpdateTransport.INDEX_TYPES),
        )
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
