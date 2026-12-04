package com.jeffers.phonediary.limits

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilitySettingsObserverTest {
    @Test
    fun `observer accepts the accessibility setting and broad invalidation`() {
        assertTrue(AccessibilitySettingsObserver.isRelevantPath(null))
        assertTrue(
            AccessibilitySettingsObserver.isRelevantPath(
                "/secure/enabled_accessibility_services",
            ),
        )
    }

    @Test
    fun `observer ignores unrelated secure settings`() {
        assertFalse(AccessibilitySettingsObserver.isRelevantPath("/secure/adb_enabled"))
    }
}
