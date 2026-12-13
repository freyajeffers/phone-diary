package com.jeffers.phonediary.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The header is the only part of a backup a restore can read for free.
 *
 * These tests pin what it can say before any key exists: which format, which mode, and
 * whether the file is a Phone Diary container at all — the refusals that must happen
 * before a parent's one-time restore code is named to the server.
 */
class BackupEnvelopeTest {
    private val key = ByteArray(32) { it.toByte() }
    private val plaintext = """{"schema":1}""".toByteArray()

    @Test
    fun `a key-sealed container names its format, mode and body size`() {
        val sealed = BackupCrypto.sealWithKey(plaintext, key)

        val envelope = BackupCrypto.inspect(sealed)

        // Format 2 is the 600,000-iteration, AAD-authenticated container (R10-ADV2-03). A
        // version pinned to 1 here would have said the stronger format was never written.
        assertEquals(2, envelope.version)
        assertEquals(BackupCrypto.Mode.KEY, envelope.mode)
        assertEquals(sealed.size - HEADER_BYTES, envelope.bodyBytes)
        assertTrue("a container with no ciphertext is not a backup", envelope.bodyBytes > 0)
    }

    @Test
    fun `a passphrase-sealed container is recognised as passphrase mode`() {
        val sealed = BackupCrypto.seal(plaintext, "correct horse battery".toCharArray())

        assertEquals(BackupCrypto.Mode.PASSPHRASE, BackupCrypto.inspect(sealed).mode)
    }

    @Test
    fun `a file that is not ours is refused`() {
        try {
            BackupCrypto.inspect("not a backup at all, just text".toByteArray())
            fail("a foreign file must not be read as a backup")
        } catch (expected: BackupCrypto.NotBackup) {
            assertTrue(expected.message!!.contains("not a Phone Diary backup"))
        }
    }

    @Test
    fun `a file shorter than its own header is refused`() {
        val sealed = BackupCrypto.sealWithKey(plaintext, key)
        // Empty, just the magic, and a header with no ciphertext behind it.
        listOf(0, 4, HEADER_BYTES).forEach { size ->
            try {
                BackupCrypto.inspect(sealed.copyOf(size))
                fail("a $size-byte file must not be read as a backup")
            } catch (expected: BackupCrypto.NotBackup) {
                // expected: the size check runs before the mode or body is trusted
            }
        }
    }

    @Test
    fun `a newer format is refused and the format number is named`() {
        val sealed = BackupCrypto.sealWithKey(plaintext, key).copyOf()
        sealed[4] = 9

        try {
            BackupCrypto.inspect(sealed)
            fail("a format this build does not read must not be opened")
        } catch (expected: BackupCrypto.NotBackup) {
            assertTrue(expected.message!!, expected.message!!.contains("format 9"))
        }
    }

    @Test
    fun `an unknown mode byte is refused`() {
        val sealed = BackupCrypto.sealWithKey(plaintext, key).copyOf()
        sealed[5] = 7

        try {
            BackupCrypto.inspect(sealed)
            fail("a container in an unknown mode must not be guessed at")
        } catch (expected: BackupCrypto.NotBackup) {
            assertTrue(expected.message!!.contains("not a Phone Diary backup"))
        }
    }

    private companion object {
        /** `PDBK` + version + mode + 16-byte salt + 12-byte IV. */
        const val HEADER_BYTES = 4 + 2 + 16 + 12
    }
}
