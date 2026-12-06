package com.jeffers.phonediary.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The order a restore runs in is the safety property this file pins.
 *
 * A restore has two irreversible steps and they are not equal: the server spends a
 * parent's one-time code the moment it releases the device's backup key, while the
 * phone only loses its diary when local state is cleared. The tests below are about
 * never paying the second for a file that fails the first, and never spending the
 * code on a file that could have been refused for free.
 */
class RestoreFlowTest {
    private val key = ByteArray(32) { it.toByte() }
    private val payload = """{"schema":1,"packageName":"com.jeffers.phonediary"}""".toByteArray()
    private val sealed = BackupCrypto.sealWithKey(payload, key)

    private class Recorder {
        val events = mutableListOf<String>()
    }

    /** Each step records itself, so the assertion can be about order and not just effect. */
    private fun flow(recorder: Recorder): RestoreFlow<String, String, String> =
        RestoreFlow(
            digest = { bytes ->
                val digest = BackupService.sha256Hex(bytes)
                recorder.events += "digest"
                digest
            },
            spend = { code, sha256 ->
                recorder.events += "spend:$code:$sha256"
                "authorization"
            },
            verify = { bytes, authorization ->
                recorder.events += "verify:$authorization:${bytes.size}"
                "verified"
            },
            apply = { verified ->
                recorder.events += "apply:$verified"
                "applied"
            },
        )

    // --- refusals that must cost nothing

    @Test
    fun `a file that is not a backup is refused before the code is spent`() {
        val recorder = Recorder()
        try {
            flow(recorder).restore("not a backup, just text".toByteArray(), "ABCDEFGHJK")
            fail("a foreign file must not reach the server")
        } catch (expected: BackupCrypto.NotBackup) {
            assertTrue(expected.message!!.isNotBlank())
        }
        assertEquals(emptyList<String>(), recorder.events)
    }

    @Test
    fun `a passphrase-sealed backup is refused before the code is spent`() {
        // This path has no passphrase to offer, so it can never open the file — which is
        // exactly why it must not spend a code discovering that after the fact.
        val recorder = Recorder()
        val sealedWithPassphrase = BackupCrypto.seal(payload, "correct horse battery".toCharArray())
        try {
            flow(recorder).restore(sealedWithPassphrase, "ABCDEFGHJK")
            fail("a passphrase-sealed file cannot be opened by a restore code")
        } catch (expected: BackupCrypto.NotBackup) {
            assertTrue(expected.message!!.contains("passphrase"))
        }
        assertEquals(emptyList<String>(), recorder.events)
    }

    @Test
    fun `an oversized file is refused before the code is spent`() {
        val recorder = Recorder()
        val oversized = ByteArray(RestoreFlow.MAX_BACKUP_BYTES + 1)
        try {
            flow(recorder).restore(oversized, "ABCDEFGHJK")
            fail("a file larger than any backup must not spend a code")
        } catch (expected: BackupCrypto.NotBackup) {
            assertTrue(expected.message!!.contains("larger"))
        }
        assertEquals(emptyList<String>(), recorder.events)
    }

    @Test
    fun `an empty file is refused before the code is spent`() {
        val recorder = Recorder()
        try {
            flow(recorder).restore(ByteArray(0), "ABCDEFGHJK")
            fail("an empty file must not spend a code")
        } catch (expected: BackupCrypto.NotBackup) {
            assertTrue(expected.message!!.contains("empty"))
        }
        assertEquals(emptyList<String>(), recorder.events)
    }

    // --- the irreversible steps

    @Test
    fun `a verified payload is applied once, after the code is spent`() {
        val recorder = Recorder()

        val result = flow(recorder).restore(sealed, "ABCDEFGHJK")

        assertEquals("applied", result)
        assertEquals(4, recorder.events.size)
        assertEquals("digest", recorder.events[0])
        // The digest handed to the server is the digest of the bytes that were sealed.
        assertEquals("spend:ABCDEFGHJK:${BackupService.sha256Hex(sealed)}", recorder.events[1])
        assertEquals("verify:authorization:${sealed.size}", recorder.events[2])
        assertEquals("apply:verified", recorder.events[3])
    }

    @Test
    fun `the bytes that are hashed are the bytes that are opened`() {
        // A second read of the same document provider can return different content; one
        // array cannot. Identity is the assertion, not equality.
        var hashed: ByteArray? = null
        var opened: ByteArray? = null
        val flow =
            RestoreFlow<String, String, String>(
                digest = { bytes ->
                    hashed = bytes
                    "digest"
                },
                spend = { _, _ -> "authorization" },
                verify = { bytes, _ ->
                    opened = bytes
                    "verified"
                },
                apply = { it },
            )

        flow.restore(sealed, "ABCDEFGHJK")

        assertSame(hashed, opened)
    }

    @Test
    fun `a payload that cannot be opened is never applied, and the code is named as spent`() {
        val recorder = Recorder()
        val failing =
            RestoreFlow<String, String, String>(
                digest = {
                    recorder.events += "digest"
                    "digest"
                },
                spend = { _, _ ->
                    recorder.events += "spend"
                    "authorization"
                },
                verify = { _, _ ->
                    recorder.events += "verify"
                    throw BackupService.Unreadable(IllegalStateException("wrong key"))
                },
                apply = {
                    recorder.events += "apply"
                    it
                },
            )

        try {
            failing.restore(sealed, "ABCDEFGHJK")
            fail("a payload the key does not open must not be applied")
        } catch (expected: RestoreFlow.PayloadRejected) {
            val message = expected.message!!
            assertTrue(message, message.contains("does not open"))
            assertTrue(message, message.contains("Nothing on this phone was changed"))
            assertTrue(message, message.contains("restore code has been used"))
        }
        // The order stopped at the refusal: no clearing, no writing.
        assertEquals(listOf("digest", "spend", "verify"), recorder.events)
    }

    @Test
    fun `a code the server refuses stops the restore before anything is verified`() {
        val recorder = Recorder()
        val refusing =
            RestoreFlow<String, String, String>(
                digest = {
                    recorder.events += "digest"
                    "digest"
                },
                spend = { _, _ ->
                    recorder.events += "spend"
                    throw IllegalArgumentException("that restore code is not valid")
                },
                verify = { _, _ ->
                    recorder.events += "verify"
                    "verified"
                },
                apply = {
                    recorder.events += "apply"
                    it
                },
            )

        try {
            refusing.restore(sealed, "WRONGCODE9")
            fail("a refused code must not continue to the payload")
        } catch (expected: IllegalArgumentException) {
            assertEquals("that restore code is not valid", expected.message)
        }
        assertEquals(listOf("digest", "spend"), recorder.events)
    }
}
