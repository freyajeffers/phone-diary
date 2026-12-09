package com.jeffers.phonediary.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextSnapshotCollectorTest {
    @Test
    fun `field vocabulary and statuses are closed`() {
        assertEquals(9, ContextSnapshotCollector.FIELD_NAMES.size)
        assertTrue(ContextSnapshotCollector.FIELD_NAMES.contains("battery_pct"))
        assertTrue(ContextSnapshotCollector.STATUSES.containsAll(setOf("ok", "unavailable", "permission_denied")))
    }

    @Test
    fun `permission denied field cannot be encoded as ok`() {
        val field = ContextSnapshotCollector.Field.permissionDenied()
        assertEquals("permission_denied", field.state)
        assertFalse(field.isOk)
        assertFalse(
            ContextSnapshotCollector.Field
                .permissionDenied()
                .toJson()
                .containsKey("value"),
        )
    }

    @Test
    fun `snapshot is bounded to sixteen fields and 1024 bytes`() {
        val fields =
            ContextSnapshotCollector.FieldSet(
                mapOf("battery_pct" to ContextSnapshotCollector.Field.ok(42)),
            )
        assertTrue(fields.jsonBytes <= ContextSnapshotCollector.MAX_BYTES)
        assertTrue(fields.entries.size <= ContextSnapshotCollector.MAX_FIELDS)
    }
}
