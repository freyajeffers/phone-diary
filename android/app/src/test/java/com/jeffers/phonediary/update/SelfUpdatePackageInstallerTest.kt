package com.jeffers.phonediary.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * The install path's two promises: the staged bytes are the indexed bytes (R9-UP-02), and the
 * signature scheme never gets weaker than what the phone already runs (R9-UP-01).
 */
class SelfUpdatePackageInstallerTest {
    private fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    @Test
    fun `staging hashes exactly the bytes it writes`() {
        val payload = ByteArray(200_000) { index -> (index % 251).toByte() }
        val sink = ByteArrayOutputStream()

        val staged =
            SessionStaging.stageBytes(
                ByteArrayInputStream(payload),
                sink,
                expectedSize = payload.size.toLong(),
                expectedSha256 = sha256(payload),
            )

        assertEquals(payload.size.toLong(), staged.bytes)
        assertEquals(sha256(payload), staged.sha256)
        assertTrue(payload.contentEquals(sink.toByteArray()))
    }

    @Test(expected = SecurityException::class)
    fun `staging aborts when the artifact changes after its earlier verification`() {
        val original = "verified bytes".toByteArray()
        val mutated = "mutated bytes".toByteArray()
        val artifact = File.createTempFile("pd-race-", ".apk")
        try {
            Files.write(artifact.toPath(), original)
            val verifiedDigest = sha256(original)
            Files.write(artifact.toPath(), mutated)

            artifact.inputStream().use { input ->
                SessionStaging.stageBytes(
                    input = input,
                    output = ByteArrayOutputStream(),
                    expectedSize = original.size.toLong(),
                    expectedSha256 = verifiedDigest,
                )
            }
        } finally {
            artifact.delete()
        }
    }

    @Test(expected = SecurityException::class)
    fun `staging refuses bytes whose digest is not the indexed digest`() {
        val payload = "expected payload".toByteArray()

        SessionStaging.stageBytes(
            ByteArrayInputStream(payload),
            ByteArrayOutputStream(),
            expectedSize = payload.size.toLong(),
            expectedSha256 = sha256("something else".toByteArray()),
        )
    }

    @Test(expected = SecurityException::class)
    fun `staging refuses a stream that is longer than the index says`() {
        val payload = "a longer payload than the index names".toByteArray()

        SessionStaging.stageBytes(
            ByteArrayInputStream(payload),
            ByteArrayOutputStream(),
            expectedSize = 4,
            expectedSha256 = sha256(payload),
        )
    }

    @Test(expected = SecurityException::class)
    fun `staging refuses a stream that ends early`() {
        val payload = "short".toByteArray()

        SessionStaging.stageBytes(
            ByteArrayInputStream(payload),
            ByteArrayOutputStream(),
            expectedSize = payload.size + 10L,
            expectedSha256 = sha256(payload),
        )
    }

    @Test
    fun `hex comparison is length checked and case insensitive`() {
        assertTrue(SessionStaging.constantTimeEquals("abcdef", "ABCDEF"))
        assertFalse(SessionStaging.constantTimeEquals("abcdef", "abcdee"))
        assertFalse(SessionStaging.constantTimeEquals("abcdef", "abcde"))
        assertFalse(SessionStaging.constantTimeEquals("", "0"))
    }

    @Test
    fun `an unsigned or v1-only candidate never installs`() {
        assertEquals(
            "candidate_apk_unsigned_or_v1_only",
            SelfUpdatePackageInstaller.selectSchemeVerdict(null, null),
        )
        assertEquals(
            "candidate_apk_unsigned_or_v1_only",
            SelfUpdatePackageInstaller.selectSchemeVerdict(
                ApkSignatureBlocks.Blocks(v2 = true, v3 = true),
                ApkSignatureBlocks.Blocks(v2 = false, v3 = false),
            ),
        )
        assertNull(
            SelfUpdatePackageInstaller.selectSchemeVerdict(null, ApkSignatureBlocks.Blocks(true, false)),
        )
    }

    @Test
    fun `a v2-only candidate cannot replace a v3-signed install`() {
        assertEquals(
            "signature_scheme_downgrade",
            SelfUpdatePackageInstaller.selectSchemeVerdict(
                ApkSignatureBlocks.Blocks(v2 = true, v3 = true),
                ApkSignatureBlocks.Blocks(v2 = true, v3 = false),
            ),
        )
        assertNull(
            SelfUpdatePackageInstaller.selectSchemeVerdict(
                ApkSignatureBlocks.Blocks(v2 = true, v3 = false),
                ApkSignatureBlocks.Blocks(v2 = true, v3 = true),
            ),
        )
    }

    @Test
    fun `the verifier reads a v2 pair out of a signing block and ignores unknown ids`() {
        val payload = blockOf(0x7109871aL to byteArrayOf(1, 2, 3), 0x504b4453L to byteArrayOf(4))

        assertEquals(ApkSignatureBlocks.Blocks(v2 = true, v3 = false), ApkSignatureBlocks.parsePairs(payload))
    }

    @Test
    fun `the verifier finds the v3 pair`() {
        val payload = blockOf(0x7109871aL to byteArrayOf(1), 0xf05368c0L to byteArrayOf(2))

        assertEquals(ApkSignatureBlocks.Blocks(v2 = true, v3 = true), ApkSignatureBlocks.parsePairs(payload))
    }

    @Test
    fun `a file with no signing block reads as unsigned`() {
        val plain = File.createTempFile("pd-plain-", ".apk")
        try {
            Files.write(plain.toPath(), ByteArray(4_000) { 0x41 })
            assertNull(ApkSignatureBlocks.read(plain))
        } finally {
            plain.delete()
        }
    }

    @Test
    fun `a zip-shaped file with a signing block is read end to end`() {
        // A minimal central-directory record preceded by a signing block carrying one v2 pair.
        val pairs = blockOf(0x7109871aL to byteArrayOf(9, 9))
        val blockSize = pairs.size + 24L
        val centralDirectoryOffset = 8 + blockSize
        val buffer = ByteArrayOutputStream()
        // The block is framed by its own length on both sides.
        buffer.write(longLe(blockSize))
        buffer.write(pairs)
        buffer.write(longLe(blockSize))
        buffer.write("APK Sig Block 42".toByteArray(Charsets.US_ASCII))
        // End of central directory: signature, then the offset of the directory.
        buffer.write(intLe(0x06054b50))
        buffer.write(ByteArray(12))
        buffer.write(intLe(centralDirectoryOffset.toInt()))
        buffer.write(ByteArray(2))
        val bytes = buffer.toByteArray()
        val apk = File.createTempFile("pd-signed-", ".apk")
        try {
            Files.write(apk.toPath(), bytes)
            assertEquals(ApkSignatureBlocks.Blocks(v2 = true, v3 = false), ApkSignatureBlocks.read(apk))
        } finally {
            apk.delete()
        }
    }

    private fun blockOf(vararg pairs: Pair<Long, ByteArray>): ByteArray {
        val buffer = ByteArrayOutputStream()
        pairs.forEach { (id, value) ->
            buffer.write(longLe(value.size + 4L))
            buffer.write(intLe(id.toInt()))
            buffer.write(value)
        }
        return buffer.toByteArray()
    }

    private fun intLe(value: Int): ByteArray =
        byteArrayOf(
            (value and 0xff).toByte(),
            ((value shr 8) and 0xff).toByte(),
            ((value shr 16) and 0xff).toByte(),
            ((value shr 24) and 0xff).toByte(),
        )

    private fun longLe(value: Long): ByteArray = intLe(value.toInt()) + intLe((value shr 32).toInt())
}
