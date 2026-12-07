package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * `retention_days` is written by the sync worker as an Int. The onboarding screen
 * read it with getString and crashed on launch (`ClassCastException: Integer cannot
 * be cast to String`) — on the screen a parent sees while setting up a phone, so the
 * app looked broken the moment it was opened on an already-used device.
 */
class CaptureBlocklistRetentionTest {
    @Test
    fun `an Int is accepted, because that is what the sync worker writes`() {
        assertEquals(30, CaptureBlocklist.retentionFrom(30))
    }

    @Test
    fun `a String is still accepted`() {
        assertEquals(14, CaptureBlocklist.retentionFrom("14"))
    }

    @Test
    fun `values outside the documented window are clamped, not trusted`() {
        assertEquals(90, CaptureBlocklist.retentionFrom(5000))
        assertEquals(1, CaptureBlocklist.retentionFrom(0))
    }

    @Test
    fun `anything unreadable falls back to a week rather than crashing`() {
        assertEquals(7, CaptureBlocklist.retentionFrom(null))
        assertEquals(7, CaptureBlocklist.retentionFrom("often"))
        assertEquals(7, CaptureBlocklist.retentionFrom(3.5))
    }
}
