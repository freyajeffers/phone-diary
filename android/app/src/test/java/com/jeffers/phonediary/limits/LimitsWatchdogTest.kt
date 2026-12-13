package com.jeffers.phonediary.limits

import android.provider.Settings
import com.jeffers.phonediary.data.AccessibilityState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The watchdog had no tests at all, which is how it ended up fully written and, for a while,
 * believed unwired. These pin the two conditions that decide whether a phone is "paused":
 * there must be a limit to enforce, and the service that enforces it must be off.
 */
class LimitsWatchdogTest {
    private val ourService = AccessibilityState.COMPONENT

    @Test
    fun `a phone with limits and the service off is paused`() {
        assertTrue(LimitsWatchdog.pausedFrom(guardNeeded = true, services = null, master = 0))
    }

    @Test
    fun `a phone with limits and the service on is not paused`() {
        assertFalse(
            LimitsWatchdog.pausedFrom(guardNeeded = true, services = ourService, master = 1),
        )
    }

    @Test
    fun `a policy with nothing to enforce is never paused, whatever the service state`() {
        // Otherwise every freshly paired phone shows "time limits are paused" before a
        // parent has set anything, and the notice becomes wallpaper.
        assertFalse(LimitsWatchdog.pausedFrom(guardNeeded = false, services = null, master = 0))
        assertFalse(LimitsWatchdog.pausedFrom(guardNeeded = false, services = ourService, master = 1))
    }

    @Test
    fun `the master toggle alone is not enough when the service is not listed`() {
        assertTrue(LimitsWatchdog.pausedFrom(guardNeeded = true, services = null, master = 1))
        assertTrue(
            LimitsWatchdog.pausedFrom(guardNeeded = true, services = "com.other/.Service", master = 1),
        )
    }

    @Test
    fun `the notification target opens accessibility settings`() {
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, LimitsWatchdog.accessibilitySettingsAction())
    }
}
