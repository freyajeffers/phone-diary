package com.jeffers.phonediary.apps

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * `retention_days` is written by the sync worker as an Int. The onboarding screen
 * read it with getString and crashed on launch (`ClassCastException: Integer cannot
 * be cast to String`) — on the screen a parent sees while setting up a phone, so the
 * app looked broken the moment it was opened on an already-used device.
 */
class CapturePolicyRetentionTest {

    @Test
    fun `an Int is accepted, because that is what the sync worker writes`() {
        assertEquals(30, CapturePolicy.retentionFrom(30))
    }

    @Test
    fun `a String is still accepted`() {
        assertEquals(14, CapturePolicy.retentionFrom("14"))
    }

    @Test
    fun `values outside the documented window are clamped, not trusted`() {
        assertEquals(90, CapturePolicy.retentionFrom(5000))
        assertEquals(1, CapturePolicy.retentionFrom(0))
    }

    @Test
    fun `anything unreadable falls back to a week rather than crashing`() {
        assertEquals(7, CapturePolicy.retentionFrom(null))
        assertEquals(7, CapturePolicy.retentionFrom("often"))
        assertEquals(7, CapturePolicy.retentionFrom(3.5))
    }
}
