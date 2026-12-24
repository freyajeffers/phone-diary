package com.jeffers.phonediary.update

import com.jeffers.phonediary.allMainSources
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/**
 * R12-AN-04/05 where they stop being values: the cached artifact and the socket.
 *
 * `DeviceOwnerAutoUpdateTest` pins the rules ([SelfUpdateTransport.verdict],
 * [SelfUpdateCache.updateDirectory], [SelfUpdateArchive.stageVerifiedArchive]); this class
 * pins that the production code is actually wired to them, and that the one HTTP client the
 * updater uses is configured to refuse redirects rather than trusting the verdict alone.
 */
class SelfUpdateCacheContractTest {
    private fun repositorySource(): String = codeOnly(mainSource("java/com/jeffers/phonediary/update/SelfUpdateRepository.kt"))

    private fun segmentOf(url: String): String = SelfUpdateChannel.segment(url)

    @Test
    fun `a staged archive from another channel is not the file this attempt reads`() {
        // Same package, same version, same digest prefix: only the channel differs.
        val base = Files.createTempDirectory("pd-channel").toFile()
        try {
            val production = segmentOf(SelfUpdatePolicy.DEFAULT_REPOSITORY_BASE_URL)
            val mirror = segmentOf("https://mirror.example.org/repo/")
            val digest = "a".repeat(64)
            val ours =
                SelfUpdateCache.verifiedApkFile(
                    SelfUpdateCache.updateDirectory(base, "com.jeffers.phonediary", production, 2026122201),
                    digest,
                )
            val theirs =
                SelfUpdateCache.verifiedApkFile(
                    SelfUpdateCache.updateDirectory(base, "com.jeffers.phonediary", mirror, 2026122201),
                    digest,
                )
            assertTrue(ours.parentFile!!.mkdirs())
            ours.writeText("production archive")
            assertFalse("a mirror's archive must not be found under the production channel", theirs.exists())
            assertEquals("production archive", ours.readText())
            assertFalse(theirs.parentFile == ours.parentFile)
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun `the download path names the channel and takes its archive from the cache`() {
        val source = repositorySource()
        assertTrue(
            "downloadAndVerify must namespace by channel",
            source.contains("SelfUpdateChannel.segment(repositoryBaseUrl)"),
        )
        assertTrue(
            "downloadAndVerify must stage through the archive writer",
            source.contains("SelfUpdateArchive.stageVerifiedArchive("),
        )
        assertTrue(
            "the sweep and the copy share one monitor",
            source.contains("synchronized(SelfUpdateCache.lock)"),
        )
    }

    @Test
    fun `the updater's one HTTP client does not follow redirects`() {
        val source = repositorySource()
        assertTrue(
            "instanceFollowRedirects=false is the first line of the redirect ban",
            source.contains("connection.instanceFollowRedirects = false"),
        )
        assertTrue(
            "the final URL is compared to the requested one, so a followed hop is still a refusal",
            source.contains(
                "SelfUpdateTransport.verdict(status, connection.contentType, acceptedTypes, redirects)",
            ),
        )
    }

    @Test
    fun `no main source opens a connection without pinning redirects off`() {
        // Every `openConnection()` in the app is a request whose answer this build reads; a
        // second client that forgot the flag would be the redirect hole reopened elsewhere.
        val offenders =
            allMainSources().filter { file ->
                val code = codeOnly(file.readText())
                code.contains("openConnection(") &&
                    !code.contains("instanceFollowRedirects = false") &&
                    !code.contains("followRedirects = false")
            }
        assertTrue("these files open a connection without refusing redirects: $offenders", offenders.isEmpty())
    }
}
