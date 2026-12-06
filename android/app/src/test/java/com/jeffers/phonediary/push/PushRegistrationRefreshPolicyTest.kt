package com.jeffers.phonediary.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PushRegistrationRefreshPolicyTest {
    @Test
    fun `healthy saved endpoint is deliberately rotated by explicit refresh`() {
        val current = registration(pendingUnregistrationId = null)

        val plan = PushRegistrationRefreshPolicy.plan(current)

        assertTrue(plan.cleanupCurrent)
        assertEquals("old-instance", plan.connectorInstanceToUnregister)
        assertTrue(plan.startNewRegistration)
    }

    @Test
    fun `pending cleanup is not replaced but refresh still starts a new generation`() {
        val current = registration(pendingUnregistrationId = "registration-id")

        val plan = PushRegistrationRefreshPolicy.plan(current)

        assertFalse(plan.cleanupCurrent)
        assertEquals("old-instance", plan.connectorInstanceToUnregister)
        assertTrue(plan.startNewRegistration)
    }

    @Test
    fun `missing endpoint starts a new registration without cleanup`() {
        val plan = PushRegistrationRefreshPolicy.plan(null)

        assertFalse(plan.cleanupCurrent)
        assertEquals(null, plan.connectorInstanceToUnregister)
        assertTrue(plan.startNewRegistration)
    }

    private fun registration(pendingUnregistrationId: String?) =
        PushRegistration(
            distributor = "org.unifiedpush.distributor.sunup",
            endpoint = "https://push.example.test/channel",
            authSecret = null,
            p256dh = null,
            auth = null,
            connectorInstance = "old-instance",
            registrationId = "registration-id",
            pendingUnregistrationId = pendingUnregistrationId,
        )
}
