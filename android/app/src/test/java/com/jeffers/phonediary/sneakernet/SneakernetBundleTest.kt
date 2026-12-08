package com.jeffers.phonediary.sneakernet

import com.jeffers.phonediary.data.DeviceEvent
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The document inside the container, in both directions.
 *
 * The phone writes the `events` direction and reads the `policy` one; the portal does the
 * reverse. Both must agree on the field names, because a rename on one side is a bundle
 * that opens and then carries nothing.
 */
class SneakernetBundleTest {
    private fun event(id: String): DeviceEvent =
        DeviceEvent(
            eventId = id,
            eventType = "NOTIFICATION_POSTED",
            observedAt = "2026-12-07T10:00:00Z",
            consentCategory = "notifications",
            payload = JsonObject(emptyMap()),
        )

    @Test
    fun `an events bundle round-trips with the identity of the phone it came from`() {
        val body =
            SneakernetBundle.read(
                SneakernetBundle.eventsBody(
                    events = listOf(event("e1"), event("e2")),
                    familyId = "family-1",
                    deviceId = "device-1",
                    createdAt = "2026-12-07T18:00:00Z",
                ),
            )

        assertEquals(SneakernetBundle.FORMAT, body.format)
        assertEquals(SneakernetBundle.VERSION, body.version)
        assertEquals(SneakernetBundle.KIND_EVENTS, body.kind)
        assertEquals("family-1", body.familyId)
        assertEquals("device-1", body.deviceId)
        assertEquals(listOf("e1", "e2"), body.events.map { it.eventId })
        assertEquals("notifications", body.events.first().consentCategory)
    }

    @Test
    fun `a policy bundle carries the same six fields the network serves`() {
        val payload =
            SneakernetBundle.PolicyPayload(
                revision = 7,
                canonical = """{"rules":{"apps":[]}}""",
                sha256 = "abc",
                keyId = "key-1",
                signingKey = "-----BEGIN PUBLIC KEY-----\nAAAA\n-----END PUBLIC KEY-----\n",
                signature = "c2ln",
            )
        val body =
            SneakernetBundle.read(
                SneakernetBundle.policyBody(payload, familyId = "f", deviceId = "d", createdAt = "now"),
            )

        assertEquals(SneakernetBundle.KIND_POLICY, body.kind)
        assertEquals(payload, body.policy)
    }

    @Test
    fun `a bundle of an unknown kind is refused by name`() {
        val json = """{"format":"phone-diary-sneakernet","version":1,"kind":"selfie","created_at":"now"}"""
        assertTrue(
            runCatching { SneakernetBundle.read(json.toByteArray()) }.exceptionOrNull()
                is SneakernetBundle.NotABundle,
        )
    }

    @Test
    fun `a document from another product is refused`() {
        val json = """{"format":"something-else","version":1,"kind":"events","created_at":"now","events":[]}"""
        assertTrue(
            runCatching { SneakernetBundle.read(json.toByteArray()) }.exceptionOrNull()
                is SneakernetBundle.NotABundle,
        )
    }

    @Test
    fun `an empty events bundle is not a bundle`() {
        val json =
            """{"format":"phone-diary-sneakernet","version":1,"kind":"events","created_at":"now","events":[]}"""
        assertTrue(
            runCatching { SneakernetBundle.read(json.toByteArray()) }.exceptionOrNull()
                is SneakernetBundle.NotABundle,
        )
    }

    @Test
    fun `an oversized file is refused before it is parsed`() {
        val huge = ByteArray(SneakernetBundle.MAX_BYTES + 1) { '{'.code.toByte() }
        val thrown = runCatching { SneakernetBundle.read(huge) }.exceptionOrNull()
        assertTrue("got $thrown", thrown is SneakernetBundle.NotABundle)
    }
}
