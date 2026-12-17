package com.jeffers.phonediary.comms

import com.jeffers.phonediary.data.advanceCommsWatermark
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CallLogCollectorTest {
    @Test
    fun `crisis and emergency call numbers are filtered before recording`() {
        assertTrue(SmsLogCollector.isCrisisAddress("911"))
        assertTrue(SmsLogCollector.isCrisisAddress("988"))
        assertTrue(SmsLogCollector.isCrisisAddress("800-273-8255"))
        assertEquals(false, SmsLogCollector.isCrisisAddress("+1 555 0100"))
    }

    @Test
    fun `watermark advances even when a filtered call is skipped`() {
        assertEquals(2_000L to 9L, advanceCommsWatermark(1_000L, 8L, 2_000L, 9L))
    }
}
