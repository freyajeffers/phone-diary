package com.jeffers.phonediary.push

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PushWakeTest {
    @Test
    fun acceptsOnlyTheContentFreeSyncMarker() {
        assertTrue(PushWake.isContentFreeSync("{\"v\":1,\"t\":\"sync\"}".toByteArray()))
    }

    @Test
    fun acceptsWhitespaceAroundTheMarkerButNoAdditionalFields() {
        assertTrue(PushWake.isContentFreeSync("  { \"t\": \"sync\", \"v\": 1 }  ".toByteArray()))
        assertFalse(PushWake.isContentFreeSync("{\"v\":1,\"t\":\"sync\",\"device_id\":\"child\"}".toByteArray()))
    }

    @Test
    fun rejectsMalformedOrUnexpectedWakeContent() {
        assertFalse(PushWake.isContentFreeSync("not-json".toByteArray()))
        assertFalse(PushWake.isContentFreeSync("{\"v\":2,\"t\":\"sync\"}".toByteArray()))
        assertFalse(PushWake.isContentFreeSync("{\"v\":1,\"t\":\"command\"}".toByteArray()))
        assertFalse(PushWake.isContentFreeSync("[]".toByteArray()))
    }
}
