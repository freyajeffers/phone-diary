package com.jeffers.phonediary.admin

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceOwnerScheduleCoordinatorTest {
    @Test
    fun `focus activity start result preserves failure for retry`() {
        assertTrue(attemptFocusActivityStart {})
        assertFalse(
            attemptFocusActivityStart {
                throw SecurityException("background start blocked")
            },
        )
    }
}
