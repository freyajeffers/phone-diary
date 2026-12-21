package com.jeffers.phonediary.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.security.DeviceKeyVault
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * R10-ADV2-01: the session never touches the disk in the clear.
 *
 * The Ed25519 key was wrapped first; the access and refresh tokens were not, so copying
 * `device.json` off the phone — the exact thing a thief with a filesystem tool does — yielded a
 * live session. These pin the wrapped shape, the migration of an older file, and the domain
 * labels that stop one ciphertext being pasted into the other's slot.
 */
@RunWith(RobolectricTestRunner::class)
class DeviceStoreTokensTest {
    private lateinit var context: Context
    private lateinit var file: File

    /** A stand-in for the Keystore: base64 of `label|plaintext`, so a wrong label is visible. */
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

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        file = File(context.noBackupFilesDir, "device.json")
        file.delete()
        // Robolectric has no AndroidKeyStore, so the production default cannot be used here.
        assertFalse(DeviceKeyVault.isAvailable())
    }

    private fun store() = DeviceStore(context, wrapSecret = wrap, unwrapSecret = unwrap, keystoreAvailable = { true })

    private fun enrollment(
        access: String = "access-token-1",
        refresh: String? = "refresh-token-1",
    ) = Enrollment(
        deviceId = "device-1",
        familyId = "family-1",
        keyFingerprint = "fingerprint",
        publicKeyPem = "public-key",
        wrappedPrivateKey = "wrapped-key",
        accessToken = access,
        refreshToken = refresh,
    )

    @Test
    fun `neither token is written in the clear`() {
        store().save(enrollment())

        val raw = file.readText()
        assertFalse("the access token must not be on disk", raw.contains("access-token-1"))
        assertFalse("the refresh token must not be on disk", raw.contains("refresh-token-1"))
        assertTrue(raw.contains("wrappedAccessToken"))
        assertTrue(raw.contains("wrappedRefreshToken"))
    }

    @Test
    fun `a saved and loaded enrollment has the same session`() {
        store().save(enrollment())
        val loaded = store().load()!!
        assertEquals("access-token-1", loaded.accessToken)
        assertEquals("refresh-token-1", loaded.refreshToken)
        assertEquals("access-token-1", loaded.toSession().accessToken)
    }

    @Test
    fun `an older plaintext enrollment is migrated on first read`() {
        // Written by the previous build: tokens in the clear, no wrapped fields.
        file.parentFile?.mkdirs()
        file.writeText(
            """
            {"deviceId":"device-1","familyId":"family-1","keyFingerprint":"fp","publicKeyPem":"pem",
             "wrappedPrivateKey":"wrapped-key","accessToken":"legacy-access","refreshToken":"legacy-refresh"}
            """.trimIndent(),
        )

        val loaded = store().load()!!
        assertEquals("legacy-access", loaded.accessToken)
        assertEquals("legacy-refresh", loaded.refreshToken)

        // The read rewrote the file in the wrapped shape.
        val raw = file.readText()
        assertFalse("the plaintext token must be gone after the migration", raw.contains("legacy-access"))
        assertTrue(raw.contains("wrappedAccessToken"))
    }

    @Test
    fun `legacy plaintext enrollment is unavailable while the Keystore is down`() {
        file.parentFile?.mkdirs()
        file.writeText(
            """
            {"deviceId":"device-1","familyId":"family-1","keyFingerprint":"fp","publicKeyPem":"pem",
             "wrappedPrivateKey":"wrapped-key","accessToken":"legacy-access","refreshToken":"legacy-refresh"}
            """.trimIndent(),
        )

        val unavailable = DeviceStore(context, wrapSecret = wrap, unwrapSecret = unwrap, keystoreAvailable = { false })
        assertNull(unavailable.load())
        assertTrue(file.readText().contains("legacy-access"))
    }

    @Test
    fun `a ciphertext from the other slot does not open`() {
        store().save(enrollment())
        val raw = file.readText()
        // Move the refresh ciphertext into the access slot, which is the transplant a shared
        // wrapping key would otherwise allow.
        val access = Regex("\"wrappedAccessToken\":\"([^\"]*)\"").find(raw)!!.groupValues[1]
        val refresh = Regex("\"wrappedRefreshToken\":\"([^\"]*)\"").find(raw)!!.groupValues[1]
        file.writeText(raw.replace(access, refresh))

        val loaded = store().load()!!
        // The access token is dropped rather than sent as ciphertext, and the refresh token
        // still opens because it is the one in its own slot.
        assertEquals("", loaded.accessToken)
        assertEquals("refresh-token-1", loaded.refreshToken)
    }

    @Test
    fun `no refresh token is a real state`() {
        store().save(enrollment(refresh = null))
        val loaded = store().load()!!
        assertEquals("access-token-1", loaded.accessToken)
        assertNull(loaded.refreshToken)
    }

    @Test
    fun `a save that cannot wrap the tokens fails instead of writing them in the clear`() {
        val target = File(context.noBackupFilesDir, "device.json")
        store().save(enrollment("old-access", "old-refresh"))
        val before = target.readText()

        val unwrappable =
            DeviceStore(
                context,
                wrapSecret = { _, _ -> error("Keystore temporarily unavailable") },
                unwrapSecret = unwrap,
            )

        assertThrows("the enrollment save must fail, not downgrade to plaintext", Exception::class.java) {
            unwrappable.save(enrollment("new-access", "new-refresh"))
        }
        assertEquals("the old sealed record must survive a failed save", before, target.readText())
        assertFalse("the new access token must not be on disk", target.readText().contains("new-access"))
        assertFalse("the new refresh token must not be on disk", target.readText().contains("new-refresh"))
    }

    @Test
    fun `malformed graduation dates never become an enrollment latch`() {
        store().save(enrollment())
        assertFalse(store().bindGraduationAtOnce("not-a-date"))
        assertTrue(store().bindGraduationAtOnce("2030-06-15T00:00:00Z"))
        assertEquals("2030-06-15T00:00:00Z", store().load()!!.graduationAt)
    }

    @Test
    fun `the graduation date is written once and never replaced`() {
        store().save(enrollment())
        assertTrue(store().bindGraduationAtOnce("2030-06-15"))
        assertFalse("a second policy does not get to move it", store().bindGraduationAtOnce("2031-06-15"))
        assertEquals("2030-06-15", store().load()!!.graduationAt)
        assertFalse(store().bindGraduationAtOnce(""))
    }
}
