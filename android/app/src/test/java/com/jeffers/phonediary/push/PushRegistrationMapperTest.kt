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

    @Test
    fun `an endpoint on the standard HTTPS port is accepted`() {
        val registration =
            PushRegistrationMapper.map(
                distributor = "org.example.distributor",
                endpoint = "https://push.example.test:443/endpoint/abc",
                authSecret = null,
                p256dh = null,
                auth = null,
                instance = "default",
            )
        assertEquals("https://push.example.test:443/endpoint/abc", registration.endpoint)
    }

    @Test
    fun `literal loopback, RFC1918 and link-local addresses are refused (R12-AN-08)`() {
        // A local UnifiedPush distributor must not be able to register a push endpoint that
        // points the relay at the phone's own loopback, its LAN or a link-local address.
        for (host in listOf("127.0.0.1", "10.1.2.3", "172.16.0.5", "192.168.1.20", "169.254.0.1", "[::1]", "localhost")) {
            val failure =
                runCatching {
                    PushRegistrationMapper.map(
                        distributor = "org.example.distributor",
                        endpoint = "https://$host/endpoint/abc",
                        authSecret = null,
                        p256dh = null,
                        auth = null,
                        instance = "default",
                    )
                }.exceptionOrNull()
            assertTrue("$host must be refused", failure is IllegalArgumentException)
        }
    }

    @Test
    fun `a non-standard port is refused (R12-AN-08)`() {
        val failure =
            runCatching {
                PushRegistrationMapper.map(
                    distributor = "org.example.distributor",
                    endpoint = "https://push.example.test:8443/endpoint/abc",
                    authSecret = null,
                    p256dh = null,
                    auth = null,
                    instance = "default",
                )
            }.exceptionOrNull()
        assertTrue("port 8443 must be refused", failure is IllegalArgumentException)
    }

    @Test
    fun `a public DNS name is still accepted, so the rule cannot refuse every endpoint`() {
        val registration =
            PushRegistrationMapper.map(
                distributor = "org.example.distributor",
                endpoint = "https://push.example.test/endpoint/abc",
                authSecret = null,
                p256dh = null,
                auth = null,
                instance = "default",
            )
        assertEquals("push.example.test", java.net.URI(registration.endpoint).host)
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
