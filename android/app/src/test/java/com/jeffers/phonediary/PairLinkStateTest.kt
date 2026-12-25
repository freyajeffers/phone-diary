package com.jeffers.phonediary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The activity's link state (T28): a cold start and a warm start must each produce a
 * request the screen can act on, a refusal must be able to replace a good code, and an
 * intent that carries no link must not erase what is already there.
 *
 * This is the state machine rather than the activity: the activity only decides when to
 * call it (onCreate on a cold start, onNewIntent on every warm start) and hands the
 * result to the screen, and the manifest test pins that the activity is singleTop so the
 * second arrival really does come here instead of stacking a second instance.
 */
class PairLinkStateTest {
    @Test
    fun `cold start and warm start each record a fresh request`() {
        val state = PairLinkState()
        val cold = state.onLink("phonediary://pair?code=ABCD2345")!!
        val warm = state.onLink("phonediary://pair?code=ABCD2345")!!
        assertNotSame(cold, warm)
        assertNotEquals(cold.serial, warm.serial)
        assertEquals("ABCD2345", warm.code)
        assertNull(warm.message)
    }

    @Test
    fun `a refused link shows its sentence and a later valid link clears it`() {
        val state = PairLinkState()
        val refused = state.onLink("phonediary://pair?code=ABCD23")!!
        assertNull(refused.code)
        assertNotNull(refused.message)

        val accepted = state.onLink("phonediary://pair?code=ABCD2345")!!
        assertEquals("ABCD2345", accepted.code)
        // A good link must not leave the previous refusal under it.
        assertNull(accepted.message)
    }

    @Test
    fun `an intent that carries no link leaves the last request alone`() {
        val state = PairLinkState()
        state.onLink("phonediary://pair?code=ABCD2345")
        assertNull(state.onLink(null))
        assertNull(state.onLink(""))
        // Another intent must not erase the link that is already on screen.
        assertEquals("ABCD2345", state.request?.code)
    }
}
