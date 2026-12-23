package com.jeffers.phonediary.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * These tests are the client's half of the wire contract. The server already
 * pins its side in pgTAP; if a field is renamed on either side, one of the two
 * suites must fail rather than the device silently uploading nothing.
 */
class SyncEnvelopeTest {
    /**
     * Production encoding omits defaults so the wire payload stays small — the
     * server coalesces a missing `source`, `completeness`, or `schema_version`
     * to the same value the default would carry. These tests therefore use an
     * encoder that emits every field, because the thing under test is the field
     * *names*, not the size optimisation.
     */
    private val strictJson =
        Json {
            encodeDefaults = true
            explicitNulls = true
        }

    private fun sample() =
        SyncEnvelope(
            cycleId = "00000000-0000-0000-0000-0000000000aa",
            events =
                listOf(
                    DeviceEvent(
                        eventId = "00000000-0000-0000-0000-000000000001",
                        eventType = "SCREEN_OFF",
                        observedAt = "2026-11-22T10:00:00Z",
                    ),
                ),
            usage =
                listOf(
                    UsageBucket(
                        localDate = "2026-11-22",
                        packageName = "com.android.chrome",
                        foregroundSeconds = 5400,
                    ),
                ),
            heartbeat = Heartbeat(appVersion = "0.1.0"),
        )

    @Test
    fun `top level keys match rpc_sync_v1`() {
        val json = strictJson.encodeToString(SyncEnvelope.serializer(), sample())
        val obj = Json.parseToJsonElement(json).jsonObject
        assertEquals(
            setOf("cycle_id", "events", "usage", "usage_truncated_package_count", "heartbeat", "command_acks", "policy_ack", "proof"),
            obj.keys,
        )
    }

    @Test
    fun `event keys match the device_events columns`() {
        val json = strictJson.encodeToString(SyncEnvelope.serializer(), sample())
        val event =
            Json
                .parseToJsonElement(json)
                .jsonObject["events"]!!
                .jsonArray[0]
                .jsonObject

        // Every key the ingest RPC reads must be present with this exact name.
        listOf(
            "event_id",
            "event_type",
            "schema_version",
            "observed_at",
            "recorded_at",
            "timezone",
            "status",
            "source",
            "consent_category",
            "consent_version",
            "policy_revision",
            "payload",
        ).forEach { key ->
            assertTrue("missing event key: $key", event.containsKey(key))
        }
    }

    @Test
    fun `usage keys match the usage_buckets columns`() {
        val json = strictJson.encodeToString(SyncEnvelope.serializer(), sample())
        val bucket =
            Json
                .parseToJsonElement(json)
                .jsonObject["usage"]!!
                .jsonArray[0]
                .jsonObject
        listOf(
            "local_date",
            "timezone",
            "package_name",
            "category",
            "foreground_seconds",
            "source",
            "completeness",
        ).forEach { key -> assertTrue("missing usage key: $key", bucket.containsKey(key)) }

        assertEquals("2026-11-22", bucket["local_date"]!!.jsonPrimitive.content)
        assertEquals("com.android.chrome", bucket["package_name"]!!.jsonPrimitive.content)
    }

    @Test
    fun `an envelope at the cap is accepted`() {
        val events =
            (1..SyncLimits.MAX_EVENTS).map {
                DeviceEvent(
                    eventId = "00000000-0000-0000-0000-0000000000${it.toString().padStart(2, '0')}",
                    eventType = "SCREEN_ON",
                    observedAt = "2026-11-22T10:00:00Z",
                )
            }
        val envelope = SyncEnvelope(cycleId = "c", events = events)
        assertTrue(envelope.validate().isEmpty())
    }

    @Test
    fun `one event over the cap is refused locally rather than by the server`() {
        val events =
            (1..(SyncLimits.MAX_EVENTS + 1)).map {
                DeviceEvent(eventId = "id-$it", eventType = "SCREEN_ON", observedAt = "2026-11-22T10:00:00Z")
            }
        val problems = SyncEnvelope(cycleId = "c", events = events).validate()
        assertEquals(1, problems.size)
        assertEquals("events", problems.first().field)
    }

    @Test
    fun `backlog splits into envelopes the server will accept`() {
        val events =
            (1..(SyncLimits.MAX_EVENTS * 2 + 7)).map {
                DeviceEvent(eventId = "id-$it", eventType = "SCREEN_ON", observedAt = "2026-11-22T10:00:00Z")
            }
        val chunks = events.chunkedForUpload()
        assertEquals(3, chunks.size)
        assertTrue(chunks.all { it.size <= SyncLimits.MAX_EVENTS })
        assertEquals(events.size, chunks.sumOf { it.size })
    }

    @Test
    fun `a 500 event three kilobyte backlog makes ordered byte bounded slices`() {
        val events = (1..SyncLimits.MAX_EVENTS).map { sequence -> largeEvent(sequence) }
        val slices = mutableListOf<List<DeviceEvent>>()
        var remaining = events
        while (remaining.isNotEmpty()) {
            val slice = remaining.takeWithinByteBudget()
            assertTrue("slicing must make progress", slice.isNotEmpty())
            assertTrue(slice.size <= SyncLimits.MAX_EVENTS)
            assertTrue(encodedEventBytes(slice) <= SyncLimits.SAFE_EVENTS_BYTES)
            slices += slice
            remaining = remaining.drop(slice.size)
        }

        assertTrue("a 3 KB x 500 backlog must be split", slices.size > 1)
        assertEquals(events, slices.flatten())
        assertTrue(
            slices
                .flatten()
                .mapNotNull { it.localSeq }
                .zipWithNext()
                .all { (a, b) -> b > a },
        )
    }

    @Test
    fun `an oversized first event is retained once and cannot produce an empty loop`() {
        val oversized = largeEvent(1, payloadBytes = SyncLimits.SAFE_EVENTS_BYTES + 10_000)
        val following = largeEvent(2)
        val remaining = listOf(oversized, following)

        val first = remaining.takeWithinByteBudget()
        val afterFirst = remaining.drop(first.size).takeWithinByteBudget()

        assertEquals(listOf(oversized), first)
        assertEquals(listOf(following), afterFirst)
        assertTrue(first.isNotEmpty())
    }

    @Test
    fun `the unsliced 500 event backlog is rejected only for its envelope byte size`() {
        val events = (1..SyncLimits.MAX_EVENTS).map { sequence -> largeEvent(sequence) }
        val problems = SyncEnvelope(cycleId = "c", events = events).validate()

        assertEquals(1, problems.size)
        assertEquals("envelope", problems.single().field)
        assertTrue(problems.single().message.contains("bytes exceeds ${SyncLimits.MAX_ENVELOPE_BYTES}"))
    }

    @Test
    fun `an empty envelope is valid and produces no chunks`() {
        assertTrue(SyncEnvelope(cycleId = "c").validate().isEmpty())
        assertTrue(emptyList<DeviceEvent>().chunkedForUpload().isEmpty())
        assertFalse(SyncEnvelope(cycleId = "c").validate().any { it.field == "events" })
    }

    private fun largeEvent(
        sequence: Int,
        payloadBytes: Int = 3_000,
    ): DeviceEvent =
        DeviceEvent(
            eventId = "id-$sequence",
            eventType = "SCREEN_ON",
            observedAt = "2026-11-22T10:00:00Z",
            payload =
                kotlinx.serialization.json.buildJsonObject {
                    put("body", "x".repeat(payloadBytes))
                },
            localSeq = sequence.toLong(),
        )

    private fun encodedEventBytes(events: List<DeviceEvent>): Int =
        SyncJson
            .encodeToString(
                kotlinx.serialization.builtins.ListSerializer(DeviceEvent.serializer()),
                events,
            ).toByteArray(Charsets.UTF_8)
            .size
}
