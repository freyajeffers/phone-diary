package com.jeffers.phonediary.sync

import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.QueueOverflow
import com.jeffers.phonediary.data.SyncEnvelope
import com.jeffers.phonediary.data.SyncJson
import com.jeffers.phonediary.data.validate
import com.jeffers.phonediary.security.DeviceKeys
import com.jeffers.phonediary.security.Ed25519
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.spec.PKCS8EncodedKeySpec

/**
 * R6-01: every event carries a monotonic sequence, and a full queue reports what it lost.
 *
 * The two halves are one finding because they answer the same question. Without the sequence
 * a gap is invisible; without the receipt a gap is silent. Either alone leaves a parent
 * reading a diary that cannot say "this week was truncated".
 */
class QueueOverflowTest {
    private fun event(
        id: String,
        type: String,
        seq: Long? = null,
    ) = DeviceEvent(
        eventId = id,
        eventType = type,
        observedAt = "2026-12-11T00:00:00.000Z",
        localSeq = seq,
    )

    @Test
    fun `local_seq is on the wire under the name the verifier reads`() {
        val encoded =
            SyncJson.encodeToString(
                DeviceEvent.serializer(),
                event("e1", "NOTIFICATION_POSTED", seq = 41_004),
            )

        assertTrue("the wire key is local_seq", encoded.contains("\"local_seq\":41004"))
    }

    @Test
    fun `an event queued by an older build carries no local_seq rather than a zero`() {
        val encoded = SyncJson.encodeToString(DeviceEvent.serializer(), event("e1", "NOTIFICATION_POSTED"))

        assertFalse(
            "a missing sequence must stay missing; zero would look like the first event of all",
            encoded.contains("local_seq"),
        )
    }

    @Test
    fun `an envelope whose sequence goes backwards is refused before it is sent`() {
        val envelope =
            SyncEnvelope(
                cycleId = "c1",
                events = listOf(event("e2", "APP_FOREGROUND_STARTED", 9), event("e1", "APP_FOREGROUND_STARTED", 8)),
            )

        assertTrue(
            "a batch that reorders the phone's own counter proves nothing about order",
            envelope.validate().any { it.field == "events[1].local_seq" },
        )
    }

    @Test
    fun `an envelope of a phone that has not upgraded yet is still accepted`() {
        val envelope =
            SyncEnvelope(
                cycleId = "c1",
                events = listOf(event("e1", "NOTIFICATION_POSTED"), event("e2", "NOTIFICATION_POSTED", 3)),
            )

        assertTrue(
            "nulls are the older build's shape, not a proof of tampering",
            envelope.validate().none { it.field.endsWith("local_seq") },
        )
    }

    @Test
    fun `collection types may be evicted and governance types may not`() {
        assertTrue(QueueOverflow.evictable("NOTIFICATION_POSTED"))
        assertTrue(QueueOverflow.evictable("SCREEN_TEXT"))
        assertTrue(QueueOverflow.evictable("LOCATION_SAMPLE"))
        assertFalse("a limit being reached is what the parent opened the diary to see", QueueOverflow.evictable("LIMIT_REACHED"))
        assertFalse(QueueOverflow.evictable("EMERGENCY_STOP_COLLECTION"))
        assertFalse("a second flood must not erase the record of the first", QueueOverflow.evictable(QueueOverflow.EVENT_TYPE))
    }

    @Test
    fun `the summary reports the exact number evicted, not the number requested`() {
        val payload =
            QueueOverflow.payload(
                eventId = "0b0b0b0b-0000-4000-8000-000000000000",
                observedAt = "2026-12-11T00:00:00.000Z",
                localSeq = 900,
                evicted = 87,
                kept = 500,
            )

        assertEquals("87", payload["evicted"]?.jsonPrimitive?.content)
        assertEquals("500", payload["kept"]?.jsonPrimitive?.content)
        assertEquals("900", payload["local_seq"]?.jsonPrimitive?.content)
        // Without the id the signature would cover a message the payload no longer names.
        assertEquals("0b0b0b0b-0000-4000-8000-000000000000", payload["signed_event_id"]?.jsonPrimitive?.content)
    }

    @Test
    fun `the signed message is domain separated and verifies against the phone's key`() {
        val keyPair = DeviceKeys.generate()
        val text =
            QueueOverflow.signedText(
                eventId = "0b0b0b0b-0000-4000-8000-000000000000",
                observedAt = "2026-12-11T00:00:00.000Z",
                localSeq = 900,
                evicted = 87,
                kept = 500,
            )

        assertTrue(
            "the tag is the first byte, so these bytes cannot be read as a policy or a command",
            String(text, Charsets.UTF_8).startsWith("${QueueOverflow.DOMAIN}\u0000"),
        )

        val private = Ed25519.keyFactory().generatePrivate(PKCS8EncodedKeySpec(keyPair.private.encoded))
        val signature =
            Ed25519.signature().run {
                initSign(private)
                update(text)
                sign()
            }

        val verified =
            Ed25519.signature().run {
                initVerify(keyPair.public)
                update(text)
                verify(signature)
            }
        assertTrue("the receipt is attributable to the key the family enrolled", verified)

        // A payload that names the same facts but was signed over a different count must not
        // verify: the signature covers the numbers, not merely the fact of an overflow.
        val tampered =
            QueueOverflow.signedText(
                eventId = "0b0b0b0b-0000-4000-8000-000000000000",
                observedAt = "2026-12-11T00:00:00.000Z",
                localSeq = 900,
                evicted = 86,
                kept = 500,
            )
        val tamperedVerifies =
            Ed25519.signature().run {
                initVerify(keyPair.public)
                update(tampered)
                verify(signature)
            }
        assertFalse(tamperedVerifies)
    }

    @Test
    fun `an unsigned summary is still a summary`() {
        val payload: JsonObject =
            QueueOverflow.payload(
                eventId = "0b0b0b0b-0000-4000-8000-000000000000",
                observedAt = "2026-12-11T00:00:00.000Z",
                localSeq = 4,
                evicted = 1,
                kept = 500,
            )

        assertNull("a phone with an unreadable Keystore loses attribution, not the receipt", payload["signature"])
        assertEquals("1", payload["evicted"]?.jsonPrimitive?.content)
    }
}
