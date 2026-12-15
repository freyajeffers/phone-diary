package com.jeffers.phonediary.comms

import com.jeffers.phonediary.data.advanceCommsWatermark
import org.junit.Assert.assertEquals
import org.junit.Test

/** R7-06: the composite (DATE, _ID) cursor advances monotonically and survives ties. */
class CommsWatermarkTest {
    @Test
    fun `a later message in the same millisecond advances the id`() {
        assertEquals(1_000L to 7L, advanceCommsWatermark(1_000L, 6L, 1_000L, 7L))
    }

    @Test
    fun `an older or same row does not move the cursor backwards`() {
        assertEquals(1_000L to 6L, advanceCommsWatermark(1_000L, 6L, 1_000L, 6L))
        assertEquals(1_000L to 6L, advanceCommsWatermark(1_000L, 6L, 999L, 99L))
    }

    @Test
    fun `a later date advances the cursor`() {
        assertEquals(2_000L to 1L, advanceCommsWatermark(1_000L, 6L, 2_000L, 1L))
    }
}
