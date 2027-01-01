package com.jeffers.phonediary.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceInfoSyncDecisionTest {
    @Test
    fun `fingerprint is deterministic regardless of map iteration order`() {
        val a = DeviceInfoSyncDecision.fingerprint(linkedMapOf("os" to "15", "model" to "Pixel"))
        val b = DeviceInfoSyncDecision.fingerprint(linkedMapOf("model" to "Pixel", "os" to "15"))
        val c = DeviceInfoSyncDecision.fingerprint(linkedMapOf("model" to "Pixel", "os" to "16"))
        assertEquals(a, b)
        assertNotEquals(a, c)
    }

    @Test
    fun `skips unchanged info within 24h and uploads on change or expiry`() {
        val fp = DeviceInfoSyncDecision.fingerprint(mapOf("os" to "15"))
        val now = 100_000_000L

        assertTrue(DeviceInfoSyncDecision.shouldUpload(null, fp, 0L, now))
        assertFalse(DeviceInfoSyncDecision.shouldUpload(fp, fp, now - 60_000L, now))
        assertTrue(
            DeviceInfoSyncDecision.shouldUpload(
                fp,
                fp,
                now - DeviceInfoSyncDecision.REFRESH_INTERVAL_MS,
                now,
            ),
        )
        assertTrue(DeviceInfoSyncDecision.shouldUpload("different", fp, now - 1_000L, now))
    }
}
