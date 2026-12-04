package com.jeffers.phonediary.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PushRegistrationMapperTest {
    @Test
    fun mapsAnHttpsEndpointAndPairedWebPushKeys() {
        val registration =
            PushRegistrationMapper.map(
                distributor = "org.example.distributor",
                endpoint = "https://push.example.test/endpoint/abc",
                authSecret = null,
                p256dh = "B".repeat(87),
                auth = "A".repeat(22),
                instance = "default",
            )

        assertEquals("org.example.distributor", registration.distributor)
        assertEquals("https://push.example.test/endpoint/abc", registration.endpoint)
        assertEquals("default", registration.connectorInstance)
        assertNull(registration.authSecret)
        assertEquals("B".repeat(87), registration.p256dh)
        assertEquals("A".repeat(22), registration.auth)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonHttpsEndpoints() {
        PushRegistrationMapper.map(
            distributor = "org.example.distributor",
            endpoint = "http://push.example.test/endpoint",
            authSecret = null,
            p256dh = null,
            auth = null,
            instance = "default",
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsPartialWebPushKeys() {
        PushRegistrationMapper.map(
            distributor = "org.example.distributor",
            endpoint = "https://push.example.test/endpoint",
            authSecret = null,
            p256dh = "B".repeat(87),
            auth = null,
            instance = "default",
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsWhitespaceInsteadOfRepairingAnEndpoint() {
        PushRegistrationMapper.map(
            distributor = "org.example.distributor",
            endpoint = " https://push.example.test/endpoint",
            authSecret = null,
            p256dh = null,
            auth = null,
            instance = "default",
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsBlankConnectorInstances() {
        PushRegistrationMapper.map(
            distributor = "org.example.distributor",
            endpoint = "https://push.example.test/endpoint",
            authSecret = null,
            p256dh = null,
            auth = null,
            instance = " ",
        )
    }

    @Test
    fun `unregistration marker belongs only to the registration generation that created it`() {
        val registration = registration(registrationId = "generation-1", pending = "generation-1")

        assertTrue(registration.hasPendingUnregistration)
        assertFalse(registration.copy(registrationId = "generation-2").hasPendingUnregistration)
    }

    private fun registration(
        registrationId: String,
        pending: String?,
    ) = PushRegistration(
        distributor = "org.example.distributor",
        endpoint = "https://push.example.test/endpoint/abc",
        authSecret = null,
        p256dh = null,
        auth = null,
        connectorInstance = "default",
        registrationId = registrationId,
        pendingUnregistrationId = pending,
    )
}
