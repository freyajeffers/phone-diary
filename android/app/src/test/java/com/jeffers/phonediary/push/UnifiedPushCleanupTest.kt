package com.jeffers.phonediary.push

import com.jeffers.phonediary.data.Enrollment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UnifiedPushCleanupTest {
    @Test
    fun `pending cleanup enrollment wins over current enrollment`() {
        val old = enrollment("old-device")
        val current = enrollment("new-device")

        assertEquals(old, PushEndpointCleanup.cleanupEnrollment(old, current))
    }

    @Test
    fun `current enrollment is used when no cleanup is pending`() {
        val current = enrollment("current-device")

        assertEquals(current, PushEndpointCleanup.cleanupEnrollment(null, current))
    }

    @Test
    fun `cleanup is skipped when neither enrollment exists`() {
        assertNull(PushEndpointCleanup.cleanupEnrollment(null, null))
    }

    private fun enrollment(deviceId: String) =
        Enrollment(
            deviceId = deviceId,
            familyId = "family",
            keyFingerprint = "fingerprint",
            publicKeyPem = "public-key",
            accessToken = "access-token",
        )
}
