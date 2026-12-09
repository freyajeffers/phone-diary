package com.jeffers.phonediary.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CommsMetadataCollectorTest {
    @Test
    fun `peer hash is lowercase sha256 hmac`() {
        val hash = CommsMetadataCollector.peerHash("family-v1", "5551234", byteArrayOf(1, 2, 3))
        assertEquals(64, hash.length)
        assertTrue(hash.matches(Regex("[0-9a-f]{64}")))
    }

    @Test
    fun `payload has no raw peer or content`() {
        val row =
            CommsMetadataCollector.Row.call(
                peer = "5551234",
                occurredAt = "2026-12-09T19:00:00Z",
                durationSeconds = 12,
                saltLabel = "family-v1",
                salt = byteArrayOf(1, 2, 3),
            )
        val json = row.toJson().toString()
        assertFalse(json.contains("5551234"))
        assertFalse(json.contains("body"))
        assertFalse(json.contains("audio"))
    }

    @Test
    fun `batch size is at most fifty`() {
        assertEquals(50, CommsMetadataCollector.batches((1..51).map { it }).first().size)
    }
}
