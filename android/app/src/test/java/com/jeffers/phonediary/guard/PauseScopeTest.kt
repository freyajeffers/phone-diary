package com.jeffers.phonediary.guard

import com.jeffers.phonediary.data.PauseScope
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pause rule is the one a parent is trusting to close the phone *and* leave
 * a way to call for help. It is pure logic so it can be tested without a device.
 */
class PauseScopeTest {
    private val exempt = setOf("com.jeffers.phonediary", "com.android.systemui", "com.android.launcher3")
    private val managed = setOf("com.android.chrome", "com.instagram.android")

    @Test
    fun `managed scope blocks only apps with a rule`() {
        assertTrue(PauseScope.shouldBlock("com.android.chrome", PauseScope.MANAGED, managed, exempt, emptySet()))
        assertFalse(PauseScope.shouldBlock("com.android.settings", PauseScope.MANAGED, managed, exempt, emptySet()))
    }

    @Test
    fun `all scope blocks apps with no rule too`() {
        assertTrue(PauseScope.shouldBlock("com.android.settings", PauseScope.ALL, managed, exempt, emptySet()))
        assertTrue(PauseScope.shouldBlock("com.android.chrome", PauseScope.ALL, managed, exempt, emptySet()))
    }

    @Test
    fun `emergency calling is never blocked, whatever the scope says`() {
        PauseScope.EMERGENCY_PACKAGES.forEach { pkg ->
            assertFalse(
                "a pause must never block $pkg",
                PauseScope.shouldBlock(pkg, PauseScope.ALL, managed, exempt, emptySet()),
            )
        }
    }

    @Test
    fun `the launcher, system UI, and this app are never blocked`() {
        exempt.forEach { pkg ->
            assertFalse("$pkg must stay usable", PauseScope.shouldBlock(pkg, PauseScope.ALL, managed, exempt, emptySet()))
        }
    }

    @Test
    fun `an unrecognised scope falls back to the narrower behaviour`() {
        // A malformed policy must not silently pause the whole phone.
        assertFalse(PauseScope.shouldBlock("com.android.settings", "everything", managed, exempt, emptySet()))
        assertTrue(PauseScope.shouldBlock("com.android.chrome", "everything", managed, exempt, emptySet()))
    }
}
