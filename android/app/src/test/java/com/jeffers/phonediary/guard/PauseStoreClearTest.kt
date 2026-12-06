package com.jeffers.phonediary.guard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Re-pairing this phone to a different family must not leave the previous family's pause
 * in place — the new family never asked for it, and the child would meet a block screen
 * naming an app nobody in that family had limited.
 *
 * The other half of the rule is what must NOT be cleared. The trusted-clock anchor is what
 * makes a pause deadline survive a clock change, so wiping it on re-pair would give a
 * re-pair the power to reset the anti-tamper state. Only the pause keys go.
 */
class PauseStoreClearTest {
    private val prefs = FakeSharedPreferences()
    private val store = PauseStore(prefs)

    @Test
    fun `clearing forgets the pause and its elapsed deadline`() {
        store.pauseUntil(System.currentTimeMillis() + 3_600_000)
        assertTrue(store.pausedUntil() > 0)

        store.clear()

        assertEquals(0L, store.pausedUntil())
        assertFalse(prefs.contains("paused_until"))
        assertFalse(prefs.contains("paused_until_elapsed"))
        assertFalse(prefs.contains("paused_boot"))
        assertFalse(store.isPaused())
    }

    @Test
    fun `clearing a pause keeps the trusted-clock anchor`() {
        store.clock()
        store.pauseUntil(System.currentTimeMillis() + 60_000)

        store.clear()

        assertTrue("a re-pair must not reset the anti-tamper anchor", prefs.contains("anchor_elapsed"))
        assertTrue(prefs.contains("anchor_wall"))
        assertTrue(prefs.contains("anchor_boot"))
    }

    @Test
    fun `clearing a store with no pause is harmless`() {
        store.clear()

        assertEquals(0L, store.pausedUntil())
        assertFalse(store.isPaused())
    }
}
