package com.jeffers.phonediary.backup

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.data.PersonFacing
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayInputStream

/**
 * What a restore refuses, and how much it is willing to hold in memory to find out (R12-A2-03).
 *
 * Two holes are pinned here. `authorization.backupVerified` was set by the server, returned to
 * the phone, and never read — so "the server does not recognise this file" changed nothing about
 * whether it was applied. And the byte limit ran on an array `readBytes()` had already grown to
 * the file's size, which is a limit that arrives after the crash it is supposed to prevent.
 */
@RunWith(RobolectricTestRunner::class)
class RestoreBoundsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private val key = ByteArray(32) { it.toByte() }

    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    private fun authorization(verified: Boolean): RestoreGate.Authorization =
        RestoreGate.Authorization(
            deviceId = DEVICE_ID,
            familyId = FAMILY_ID,
            backupKey = key,
            backupVerified = verified,
        )

    private fun sealed(payload: BackupPayload): ByteArray =
        BackupCrypto.sealWithKey(json.encodeToString(BackupPayload.serializer(), payload).toByteArray(), key)

    private fun payload(
        prefs: Map<String, Map<String, BackupPref>> = emptyMap(),
        extras: Map<String, String> = emptyMap(),
    ): BackupPayload =
        BackupPayload(
            packageName = context.packageName,
            versionName = "0.1",
            createdAt = "2026-12-13T10:00:00Z",
            device =
                BackupDevice(
                    deviceId = DEVICE_ID,
                    familyId = FAMILY_ID,
                    keyFingerprint = "fp",
                    publicKeyPem = "pem",
                    accessToken = "token",
                ),
            prefs = prefs,
            extras = extras,
        )

    private fun prefs(count: Int): Map<String, Map<String, BackupPref>> {
        val value = checkNotNull(BackupPref.of("v"))
        return (1..count).associate { i -> "file$i" to mapOf("k" to value) }
    }

    private fun refusal(
        bytes: ByteArray,
        authorization: RestoreGate.Authorization = authorization(verified = true),
    ): String =
        try {
            BackupService(context).verify(bytes, authorization)
            fail("that payload must not verify")
            ""
        } catch (expected: IllegalArgumentException) {
            expected.message.orEmpty()
        }

    @Test
    fun `a file the server does not recognise is refused before the key is used`() {
        val bytes = sealed(payload())

        // The key is the right key, so decryption would succeed: what fails is provenance.
        val message = refusal(bytes, authorization(verified = false))

        assertTrue(message, message.contains("does not recognise this file"))
    }

    @Test
    fun `a recognised file still verifies`() {
        val verified = BackupService(context).verify(sealed(payload()), authorization(verified = true))

        assertEquals(0, verified.prefFiles)
        assertTrue(verified.payload.device != null)
    }

    @Test
    fun `a schema 2 payload with old session tokens still verifies`() {
        // Old backups must keep restoring. The tokens are still decoded, but restore never
        // writes an enrollment, so they cannot come back onto the phone; the public identity
        // and the settings are what a restore carries.
        val base = payload()
        val old = base.copy(schema = 2, device = base.device!!.copy(accessToken = "old-access", refreshToken = "old-refresh"))

        val verified = BackupService(context).verify(sealed(old), authorization(verified = true))

        assertEquals(2, verified.payload.schema)
        assertEquals("old-access", verified.payload.device?.accessToken)
        assertTrue(verified.payload.device != null)
    }

    @Test
    fun `a payload with more preference files than this app writes is refused`() {
        val bytes = sealed(payload(prefs = prefs(RestoreFlow.MAX_PREF_FILES + 1)))

        val message = refusal(bytes)

        assertTrue(message, message.contains("preference files"))
    }

    @Test
    fun `a payload with more preferences than this app writes is refused`() {
        // One file, far too many keys: the file count alone does not bound the work.
        val value = checkNotNull(BackupPref.of("v"))
        val crowded =
            mapOf(
                "file1" to
                    (1..RestoreFlow.MAX_PREF_ENTRIES + 1).associate { i -> "k$i" to value },
            )
        val bytes = sealed(payload(prefs = crowded))

        val message = refusal(bytes)

        assertTrue(message, message.contains("preferences"))
    }

    @Test
    fun `a payload with more extra files than this app writes is refused`() {
        val extras = (1..RestoreFlow.MAX_EXTRAS + 1).associate { i -> "extra$i" to "AA==" }
        val bytes = sealed(payload(extras = extras))

        val message = refusal(bytes)

        assertTrue(message, message.contains("files"))
    }

    @Test
    fun `a stream longer than the cap is refused while it is being read`() {
        // Larger than one read chunk, so the refusal lands mid-stream rather than on the only
        // chunk there is.
        val cap = 1_000
        val input = ByteArrayInputStream(ByteArray(cap + BoundedRead.CHUNK_BYTES * 2))

        try {
            BoundedRead.read(input, cap)
            fail("a stream over the cap must be refused")
        } catch (expected: BoundedRead.TooLarge) {
            // The refusal arrives before the rest of the stream is consumed, so an oversized
            // file never becomes an array.
            assertTrue("the stream is not drained after the refusal", input.available() > 0)
            assertTrue(expected.message!!.contains("larger than a phone backup can be"))
        }
    }

    @Test
    fun `a stream at exactly the cap is accepted whole`() {
        val bytes = ByteArray(4_096) { i -> (i % 251).toByte() }

        assertEquals(bytes.toList(), BoundedRead.read(ByteArrayInputStream(bytes), bytes.size).toList())
    }

    @Test
    fun `one byte past the cap is refused, and the refusal is the size's`() {
        val cap = 4_096

        try {
            BoundedRead.read(ByteArrayInputStream(ByteArray(cap + 1)), cap)
            fail("one byte over the cap must be refused")
        } catch (expected: BoundedRead.TooLarge) {
            assertEquals("That file is larger than a phone backup can be.", expected.message)
        }
    }

    /**
     * A stream that reports how much of it was consumed, and never ends on its own.
     *
     * `ByteArrayInputStream.available()` is a stubbed default under this gate, so the "not
     * drained" claim has to be made by counting reads instead of asking the stream how much is
     * left. Endless on purpose: a reader that trusts the stream's length hangs here rather than
     * quietly succeeding, and one that enforces the cap stops after cap + one chunk.
     */
    private class EndlessStream : java.io.InputStream() {
        var consumed = 0
            private set

        override fun read(): Int {
            consumed++
            return 0
        }

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int {
            consumed += len
            return len
        }
    }

    @Test
    fun `an import reads its stream through the cap rather than into memory`() {
        // The path that takes an Authorization directly: `readBytes()` here would consume the
        // whole stream before `verify` ever saw the size (R12-A2-03).
        val endless = EndlessStream()

        try {
            BackupService(context).importFrom(endless, authorization(verified = true), clearExisting = false)
            fail("an oversized stream must not be imported")
        } catch (expected: BoundedRead.TooLarge) {
            assertTrue(
                "the read must stop just past the cap, not at the end of the stream: consumed ${endless.consumed}",
                endless.consumed <= RestoreFlow.MAX_BACKUP_BYTES + BoundedRead.CHUNK_BYTES,
            )
        }
    }

    @Test
    fun `a payload that fails verification is refused in a sentence a person can read`() {
        // RestoreFlow wraps whatever verify throws, and the sentence it produces is what the
        // screen shows: both new refusals must arrive as that, not as a swallowed exception.
        val flow =
            RestoreFlow<String, Unit, Unit>(
                digest = { "digest" },
                spend = { _, _ -> "authorization" },
                verify = { _, _ -> throw IllegalArgumentException("that backup is not this phone's") },
                apply = { },
            )

        val rejection =
            try {
                // A real container, so the refusal comes from verification rather than from the
                // header check that runs before the code is spent.
                flow.restore(sealed(payload()), "code")
                fail("the payload must be refused")
                error("unreachable")
            } catch (expected: RestoreFlow.PayloadRejected) {
                expected
            }

        assertTrue("a person reads it", PersonFacing::class.isInstance(rejection))
        assertTrue(rejection.message!!.contains("Nothing on this phone was changed"))
        assertTrue(rejection.message!!.contains("not this phone's"))
    }

    private companion object {
        const val DEVICE_ID = "b4a68e3a-0000-4000-8000-000000000001"
        const val FAMILY_ID = "b4a68e3a-0000-4000-8000-000000000002"
    }
}
