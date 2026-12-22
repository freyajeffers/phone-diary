package com.jeffers.phonediary.update

import android.content.pm.PackageInstaller
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DeviceOwnerAutoUpdateTest {
    private fun sha256(bytes: ByteArray): String =
        java.security.MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { byte -> "%02x".format(byte) }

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
        val channel = SelfUpdateChannel.segment(SelfUpdatePolicy.DEFAULT_REPOSITORY_BASE_URL)
        val ours = SelfUpdateCache.updateDirectory(base, "com.jeffers.phonediary", channel, 2026120102)
        val theirs = SelfUpdateCache.updateDirectory(base, "com.example.other", channel, 2026120102)
        assertTrue(ours.path != theirs.path)
        assertEquals("/tmp/pd-updates/com.jeffers.phonediary/$channel/2026120102", ours.path)
    }

    @Test
    fun `another channel or version is a different directory`() {
        // R12-AN-04: the cache is namespaced by channel and version as well as by package, so
        // an artifact staged for one can never be read by another.
        val base = File("/tmp/pd-updates")
        val production = SelfUpdateChannel.segment(SelfUpdatePolicy.DEFAULT_REPOSITORY_BASE_URL)
        val mirror = SelfUpdateChannel.segment("https://mirror.example.org/fdroid/")
        assertTrue(production != mirror)
        val ours = SelfUpdateCache.updateDirectory(base, "com.jeffers.phonediary", production, 2026120102)
        val otherChannel = SelfUpdateCache.updateDirectory(base, "com.jeffers.phonediary", mirror, 2026120102)
        val otherVersion = SelfUpdateCache.updateDirectory(base, "com.jeffers.phonediary", production, 2026120103)
        assertTrue(ours.path != otherChannel.path)
        assertTrue(ours.path != otherVersion.path)
        assertTrue(otherChannel.path != otherVersion.path)
        // A channel is one path segment, whatever the URL contains.
        assertEquals("mirror.example.org.fdroid", mirror)
        assertFalse(mirror.contains('/'))
        assertEquals("fdroid.freyajeffers.rocks.repo", production)
    }

    @Test
    fun `a channel segment cannot climb out of the update tree`() {
        val base = File("/tmp/pd-updates")
        val escaped = SelfUpdateCache.updateDirectory(base, "com.jeffers.phonediary", "../../etc", 1)
        assertEquals("/tmp/pd-updates/com.jeffers.phonediary/unknown/1", escaped.path)
        val punctuation = SelfUpdateChannel.segment("https://")
        assertEquals(SelfUpdateChannel.FALLBACK, punctuation)
        assertFalse(punctuation.contains('/'))
    }

    @Test
    fun `a package name cannot climb out of the update tree`() {
        val escaped = SelfUpdateCache.updateDirectory(File("/tmp/pd-updates"), "../../etc", "repo", 2026120102)
        assertEquals("/tmp/pd-updates/unknown/repo/2026120102", escaped.path)
        val blank = SelfUpdateCache.updateDirectory(File("/tmp/pd-updates"), "", "repo", 1)
        assertEquals("/tmp/pd-updates/unknown/repo/1", blank.path)
    }

    @Test
    fun `download files are restricted to owner read and write permissions`() {
        val file = Files.createTempFile("pd-upd-private", ".apk.part").toFile()
        try {
            SelfUpdateArchive.restrictToOwner(file)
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
    fun `a verified archive is staged under its digest and leaves no partial behind`() {
        val dir = Files.createTempDirectory("pd-upd-stage").toFile()
        try {
            val payload = "the archive this index names".toByteArray()
            val digest = sha256(payload)
            val staged =
                SelfUpdateArchive.stageVerifiedArchive(
                    directory = dir,
                    input = payload.inputStream(),
                    expectedSize = payload.size.toLong(),
                    expectedSha256 = digest,
                )
            assertEquals(SelfUpdateCache.verifiedApkFile(dir, digest), staged)
            assertTrue(payload.contentEquals(staged.readBytes()))
            assertEquals("only the verified archive remains", 1, dir.listFiles()?.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a hash mismatch deletes the artifact instead of keeping it`() {
        // R12-AN-04: bytes that are not the indexed archive must not survive the attempt,
        // under the verified name or as a partial.
        val dir = Files.createTempDirectory("pd-upd-mismatch").toFile()
        try {
            val payload = "tampered bytes".toByteArray()
            val expected = "0".repeat(64)
            val failure =
                runCatching {
                    SelfUpdateArchive.stageVerifiedArchive(
                        directory = dir,
                        input = payload.inputStream(),
                        expectedSize = payload.size.toLong(),
                        expectedSha256 = expected,
                    )
                }.exceptionOrNull()
            assertTrue("a mismatch must throw", failure is SecurityException)
            assertEquals("nothing is left in the cache", 0, dir.listFiles()?.size ?: 0)
            assertFalse(SelfUpdateCache.verifiedApkFile(dir, expected).exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `an oversized stream is deleted too`() {
        val dir = Files.createTempDirectory("pd-upd-oversize").toFile()
        try {
            val payload = "longer than the index says".toByteArray()
            val digest = sha256(payload)
            val failure =
                runCatching {
                    SelfUpdateArchive.stageVerifiedArchive(
                        directory = dir,
                        input = payload.inputStream(),
                        expectedSize = 4,
                        expectedSha256 = digest,
                    )
                }.exceptionOrNull()
            assertTrue(failure is SecurityException)
            assertEquals(0, dir.listFiles()?.size ?: 0)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `an abandoned archive is stale after a week but a fresh one is not`() {
        assertTrue(SelfUpdateCache.isStaleVerifiedArchive("3a94e1f0c2b4d8a7.apk", 7L * 24 * 3600 * 1000, 7L * 24 * 3600 * 1000))
        assertFalse(SelfUpdateCache.isStaleVerifiedArchive("3a94e1f0c2b4d8a7.apk", 1000, 7L * 24 * 3600 * 1000))
        assertFalse(
            "a partial is judged by its own, shorter rule",
            SelfUpdateCache.isStaleVerifiedArchive("partial-8291.apk.part", 7L * 24 * 3600 * 1000, 7L * 24 * 3600 * 1000),
        )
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
    fun `a 302 to a malicious host is refused, not read`() {
        // The redirect target is not even looked at: the answer is the 302 itself.
        val verdict =
            SelfUpdateTransport.verdict(
                status = 302,
                contentType = "application/vnd.android.package-archive",
                accepted = SelfUpdateTransport.APK_TYPES,
            )
        assertTrue(verdict is SelfUpdateTransport.Verdict.Refuse)
        assertTrue((verdict as SelfUpdateTransport.Verdict.Refuse).reason.contains("302"))
    }

    @Test
    fun `a 200 reached through a redirect is refused`() {
        // The hole this closes: a client that follows the hop reports only the final 200, so
        // a status-only rule accepts an archive from a host the build never named. The count
        // is carried into the verdict, and any hop at all is a refusal.
        val direct = SelfUpdateTransport.verdict(200, "application/vnd.android.package-archive", SelfUpdateTransport.APK_TYPES)
        assertEquals(SelfUpdateTransport.Verdict.Accept, direct)
        for (hops in 1..3) {
            val verdict =
                SelfUpdateTransport.verdict(
                    status = 200,
                    contentType = "application/vnd.android.package-archive",
                    accepted = SelfUpdateTransport.APK_TYPES,
                    redirectsFollowed = hops,
                )
            assertTrue("a 200 after $hops redirect(s) must be refused: $verdict", verdict is SelfUpdateTransport.Verdict.Refuse)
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
