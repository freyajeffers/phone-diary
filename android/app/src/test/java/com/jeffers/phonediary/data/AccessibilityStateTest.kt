package com.jeffers.phonediary.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The guard is an accessibility service; with it off, published limits do nothing. The
 * app claimed "This phone is set up" either way, so this check is what lets the screen
 * say the truth instead.
 */
class AccessibilityStateTest {

    @Test
    fun `our service in the enabled list, with the master switch on, means on`() {
        assertTrue(
            AccessibilityState.isOn(
                "com.android.talkback/com.android.talkback.TalkBackService:" +
                    AccessibilityState.COMPONENT,
                1,
            ),
        )
    }

    @Test
    fun `the master switch off wins regardless of the list`() {
        assertFalse(AccessibilityState.isOn(AccessibilityState.COMPONENT, 0))
    }

    @Test
    fun `another app's service is not ours`() {
        assertFalse(
            AccessibilityState.isOn("com.android.talkback/com.android.talkback.TalkBackService", 1),
        )
    }

    @Test
    fun `a short class name is accepted, because devices store it that way`() {
        assertTrue(
            AccessibilityState.isOn(
                "com.jeffers.phonediary/.guard.AppGuardService",
                1,
            ),
        )
    }

    @Test
    fun `an empty or missing setting means off`() {
        assertFalse(AccessibilityState.isOn(null, 1))
        assertFalse(AccessibilityState.isOn("", 1))
    }
}
