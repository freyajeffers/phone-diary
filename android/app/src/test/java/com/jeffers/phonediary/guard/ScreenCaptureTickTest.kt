package com.jeffers.phonediary.guard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenCaptureTickTest {
    @Test
    fun `delay is clamped to five seconds at and below the minimum`() {
        assertEquals(5_000L, ScreenCaptureTick.delayMillis(seconds = 5L))
        assertEquals(5_000L, ScreenCaptureTick.delayMillis(seconds = 0L))
        assertEquals(5_000L, ScreenCaptureTick.delayMillis(seconds = Long.MIN_VALUE))
    }

    @Test
    fun `delay is clamped to ten minutes at and above the maximum`() {
        assertEquals(600_000L, ScreenCaptureTick.delayMillis(seconds = 600L))
        assertEquals(600_000L, ScreenCaptureTick.delayMillis(seconds = 601L))
        assertEquals(600_000L, ScreenCaptureTick.delayMillis(seconds = Long.MAX_VALUE))
    }

    @Test
    fun `delay passes through unchanged for an in range value`() {
        assertEquals(42_000L, ScreenCaptureTick.delayMillis(seconds = 42L))
    }

    @Test
    fun `own package focus is rejected`() {
        assertFalse(capture(pkg = OWN_PACKAGE, ownPkg = OWN_PACKAGE))
    }

    @Test
    fun `closed capture gate is rejected`() {
        assertFalse(capture(gateOpen = false))
    }

    @Test
    fun `disallowed consent is rejected`() {
        assertFalse(capture(consentAllowed = false))
    }

    @Test
    fun `screen text is required`() {
        assertFalse(capture(requiredCategories = emptySet()))
    }

    @Test
    fun `blocked package is rejected`() {
        assertFalse(
            capture(blocked = setOf(TARGET_PACKAGE)),
        )
    }

    @Test
    fun `non interactive state is rejected`() {
        assertFalse(capture(interactive = false))
    }

    @Test
    fun `keyguard lock is rejected`() {
        assertFalse(capture(keyguardLocked = true))
    }

    @Test
    fun `an interactive allowed target with consent and screen text is accepted`() {
        assertTrue(capture())
    }

    private companion object {
        const val OWN_PACKAGE = "com.jeffers.phonediary"
        const val TARGET_PACKAGE = "com.example.target"
    }
}

private fun capture(
    pkg: String = "com.example.target",
    ownPkg: String = "com.jeffers.phonediary",
    gateOpen: Boolean = true,
    consentAllowed: Boolean = true,
    requiredCategories: Set<String> = setOf("screen_text"),
    blocked: Set<String> = emptySet(),
    interactive: Boolean = true,
    keyguardLocked: Boolean = false,
): Boolean {
    val result =
        ScreenCaptureTick.shouldCaptureOnTick(
            pkg = pkg,
            ownPkg = ownPkg,
            gateOpen = gateOpen,
            consentAllowed = consentAllowed,
            requiredCategories = requiredCategories,
            blocked = blocked,
            interactive = interactive,
            keyguardLocked = keyguardLocked,
        )
    return result
}
