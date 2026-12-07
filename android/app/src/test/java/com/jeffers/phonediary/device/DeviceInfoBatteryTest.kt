package com.jeffers.phonediary.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The battery reading, reduced to arithmetic so it can be tested without a platform.
 *
 * The number itself is not interesting; what it decides is. The server suppresses a
 * silence alert when the last thing a phone said was "about to die", so a wrong
 * percentage is either a parent not being told their child's phone went quiet or a false
 * alarm about a phone that is fine. Both are worse than no number at all, which is why a
 * reading outside its own scale is discarded rather than clamped.
 */
class DeviceInfoBatteryTest {
    @Test
    fun `a level against a 100 scale is the percentage`() {
        assertEquals("50", DeviceInfo.batteryPercent(50, 100))
        assertEquals("4", DeviceInfo.batteryPercent(4, 100))
        assertEquals("0", DeviceInfo.batteryPercent(0, 100))
        assertEquals("100", DeviceInfo.batteryPercent(100, 100))
    }

    @Test
    fun `an OEM scale is converted rather than misread`() {
        // 0..255 builds exist; 128 is half a battery, not 128%.
        assertEquals("50", DeviceInfo.batteryPercent(128, 255))
    }

    @Test
    fun `a reading the platform would not stand behind is discarded`() {
        // EXTRA_LEVEL and EXTRA_SCALE are both -1 when the sticky broadcast is missing.
        assertNull(DeviceInfo.batteryPercent(-1, -1))
        assertNull(DeviceInfo.batteryPercent(50, 0))
        // A level above its own scale is not a percentage of anything.
        assertNull(DeviceInfo.batteryPercent(120, 100))
        assertNull(DeviceInfo.batteryPercent(-5, 100))
    }
}
