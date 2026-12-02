package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class DeviceStoreTest {
    private val legacyKey = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4))

    @Test
    fun `successful legacy migration wraps the key and removes plaintext`() {
        val legacy = enrollment()

        val migrated =
            migrateLegacyEnrollment(
                stored = legacy,
                canWrap = true,
                wrap = { bytes -> "wrapped:${bytes.joinToString(",")}" },
            )

        assertEquals("wrapped:1,2,3,4", migrated.wrappedPrivateKey)
        assertNull(migrated.privateKeyPkcs8Base64)
    }

    @Test
    fun `failed legacy migration preserves enrollment for a later retry`() {
        val legacy = enrollment()

        val preserved =
            migrateLegacyEnrollment(
                stored = legacy,
                canWrap = true,
                wrap = { error("Keystore temporarily unavailable") },
            )

        assertEquals(legacy, preserved)
        assertTrue(preserved.privateKeyPkcs8Base64 != null)
    }

    @Test
    fun `unavailable wrapping leaves a legacy enrollment visible`() {
        val legacy = enrollment()

        val preserved =
            migrateLegacyEnrollment(
                stored = legacy,
                canWrap = false,
                wrap = { error("must not be called") },
            )

        assertEquals(legacy, preserved)
    }

    private fun enrollment() =
        Enrollment(
            deviceId = "device-1",
            familyId = "family-1",
            keyFingerprint = "fingerprint",
            publicKeyPem = "public-key",
            privateKeyPkcs8Base64 = legacyKey,
            accessToken = "access-token",
        )
}
