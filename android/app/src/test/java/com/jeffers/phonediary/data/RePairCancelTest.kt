package com.jeffers.phonediary.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.security.VaultDomains
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * What a cancelled re-pair leaves behind: the enrollment it found, byte for byte.
 *
 * [DeviceRePairTest] proves the decision (a cancel before the commit saves nothing); this
 * proves the consequence on the real encrypted [DeviceStore] -- the file on disk is
 * unchanged, so the previous enrollment is still usable -- and the other half of the rule:
 * a cancel after the save has begun is refused, and the save it would have undone is on
 * disk.
 *
 * The Keystore is stood in for exactly as in [DeviceStoreRecoveryTest], so the wrapping is
 * real code and the comparison is of real bytes rather than of an in-memory object.
 */
@RunWith(RobolectricTestRunner::class)
class RePairCancelTest {
    private lateinit var context: Context
    private lateinit var file: File

    private val wrap: (ByteArray, String) -> String = { bytes, aad ->
        java.util.Base64
            .getEncoder()
            .encodeToString("$aad|".toByteArray() + bytes)
    }
    private val unwrap: (String, String) -> ByteArray = { stored, aad ->
        val raw =
            java.util.Base64
                .getDecoder()
                .decode(stored)
        val prefix = "$aad|".toByteArray()
        require(raw.size > prefix.size && raw.copyOfRange(0, prefix.size).contentEquals(prefix)) {
            "ciphertext was written for a different slot"
        }
        raw.copyOfRange(prefix.size, raw.size)
    }
    private val sealed: (String) -> Boolean = { value ->
        runCatching {
            String(
                java.util.Base64
                    .getDecoder()
                    .decode(value),
                Charsets.UTF_8,
            ).substringBefore('|')
                .startsWith("device_state/")
        }.getOrDefault(false)
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        file = File(context.noBackupFilesDir, "device.json")
        listOf(file, File(context.noBackupFilesDir, "device.json.bak")).forEach { it.delete() }
    }

    private fun store() =
        DeviceStore(
            context,
            wrapSecret = wrap,
            unwrapSecret = unwrap,
            isSealed = sealed,
            keystoreAvailable = { true },
        )

    private fun enrollment() =
        Enrollment(
            deviceId = "device-1",
            familyId = "family-1",
            familyName = "The Jeffers",
            deviceName = "Freya phone",
            keyFingerprint = "old-fingerprint",
            publicKeyPem = "old-public-key",
            wrappedPrivateKey = wrap(byteArrayOf(1, 2, 3), VaultDomains.DEVICE_PRIVATE_KEY),
            accessToken = "old-access",
            refreshToken = "old-refresh",
            expiresAtEpochSeconds = 4_102_444_800,
            policyRevision = 7,
        )

    private val request =
        RePairRequest(
            code = "ABCD2345",
            nickname = "Freya phone",
            publicKeyPem = "new-public-key",
            keyFingerprint = "new-fingerprint",
            installId = "install-1",
            deviceId = "device-1",
            familyId = "family-1",
        )

    /** The exchange a successful server answer produces, with the real store as its save. */
    private fun exchangeSavingWith(
        stored: DeviceStore,
        onVerified: () -> Unit = {},
    ): RePairExchange =
        RePairExchange(
            verify = { _, _, _ ->
                onVerified()
                DeviceIdentity(DeviceIdentityState.ACTIVE, deviceId = "device-1", familyId = "family-1")
            },
            enroll = { req ->
                buildJsonObject {
                    put("device_id", req.deviceId)
                    put("family_id", req.familyId)
                    put("family_name", "The Jeffers")
                    put("reused", "true")
                }
            },
            save = { enrollment ->
                val toStore =
                    enrollment.copy(
                        accessToken = "new-access",
                        refreshToken = "new-refresh",
                        expiresAtEpochSeconds = 4_102_444_800,
                    )
                stored.replaceEnrollmentAuthoritatively(toStore)
                toStore
            },
        )

    @Test
    fun `a cancelled attempt keeps the stored enrollment byte-identical`() {
        store().save(enrollment())
        val before = file.readBytes()
        val attempt = PairingAttempt()
        // Cancel arrives while the verify call is out -- the realistic moment.
        val exchange = exchangeSavingWith(store(), onVerified = { assertTrue(attempt.cancel()) })

        val failure = RePair.run(store().load()!!, request, exchange, attempt).exceptionOrNull()

        assertTrue("the attempt reports cancellation", failure is PairingCancelled)
        assertTrue(
            "the enrollment on disk must be exactly what it was",
            before.contentEquals(file.readBytes()),
        )
        val loaded = store().load()!!
        assertEquals("device-1", loaded.deviceId)
        assertEquals("the old session is still usable", "old-access", loaded.accessToken)
        assertEquals("and the old cached policy revision is untouched", 7, loaded.policyRevision)
    }

    @Test
    fun `a cancel after the save started does not undo it`() {
        store().save(enrollment())
        val before = file.readBytes()
        val attempt = PairingAttempt()
        var cancelFromTheSave: Boolean? = null
        val exchange = exchangeSavingWith(store())
        val racing =
            RePairExchange(
                verify = exchange.verify,
                enroll = exchange.enroll,
                save = { enrollment ->
                    // Pressed exactly while the authoritative write is running.
                    cancelFromTheSave = attempt.cancel()
                    exchange.save(enrollment)
                },
            )

        val outcome = RePair.run(store().load()!!, request, racing, attempt).getOrThrow()

        assertEquals("the cancel is refused once the save has begun", false, cancelFromTheSave)
        assertTrue(outcome is RePairOutcome.Reconnected)
        assertFalse("the saved file is not the one that was there before", before.contentEquals(file.readBytes()))
        val loaded = store().load()!!
        assertEquals("the binding the server confirmed is what is stored", "new-fingerprint", loaded.keyFingerprint)
        assertEquals("new-access", loaded.accessToken)
        assertEquals("device-1", loaded.deviceId)
    }
}
