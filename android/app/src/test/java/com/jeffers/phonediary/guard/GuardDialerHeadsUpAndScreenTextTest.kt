package com.jeffers.phonediary.guard

import com.jeffers.phonediary.guard.LimitHeadsUp.Action
import com.jeffers.phonediary.guard.LimitHeadsUp.NoticeState
import com.jeffers.phonediary.screen.ScreenText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The three promises of work unit `W01-06`, kept in one place so a regression in any of
 * them fails by the card's own name.
 *
 * The detail for the first two lives beside the code that makes them — [GuardDialerExemptionTest]
 * for the resolved dialer, [LimitHeadsUpTest] for the warning's day — so only the headline
 * each card promised is repeated here. The third (`T60`) is new: a capture that ended in
 * the middle of an emoji was not a valid string.
 */
class GuardDialerHeadsUpAndScreenTextTest {
    // --- T41: a pause still leaves a phone that can call -------------------------

    @Test
    fun `a pause still leaves the resolved dialer reachable`() {
        assertFalse(
            PauseScope.shouldBlock(
                "com.samsung.android.dialer",
                PauseScope.ALL,
                managedPackages = emptySet(),
                exemptPackages = emptySet(),
                dialerPackages = setOf("com.samsung.android.dialer", "com.samsung.android.incallui"),
            ),
        )
    }

    // --- T26: the warning is spent once a day ----------------------------------

    @Test
    fun `the five minute warning is still spent once per day`() {
        assertEquals(Action.POST, LimitHeadsUp.decide(300, NoticeState.NONE))
        assertEquals(Action.NONE, LimitHeadsUp.decide(299, NoticeState.POSTED))
    }

    // --- T60: a cut never lands inside a surrogate pair ------------------------

    @Test
    fun `a cut inside a pair steps back one character`() {
        // "ab" then U+1F600 (a high surrogate followed by a low one), then "cd".
        val result = ScreenText.normalise("ab\uD83D\uDE00cd", limit = 3)

        assertEquals("ab", result.text)
        assertTrue(result.truncated)
        assertFalse(Character.isHighSurrogate(result.text.last()))
    }

    @Test
    fun `a cut on the pair's boundary keeps it whole`() {
        val result = ScreenText.normalise("ab\uD83D\uDE00cd", limit = 4)

        assertEquals("ab\uD83D\uDE00", result.text)
        assertTrue(result.truncated)
    }

    @Test
    fun `no cut of an emoji screen leaves a lone surrogate`() {
        // Every possible cut through a string that is nothing but pairs: one of these used
        // to produce a string that could not be encoded, and `take(limit)` would have failed
        // for exactly half of them.
        val emojiScreen = "ab\uD83D\uDE00cd\uD83C\uDF89ef"
        for (limit in 1..emojiScreen.length) {
            val result = ScreenText.normalise(emojiScreen, limit = limit)
            assertTrue(result.text.length <= limit)
            assertNoLoneSurrogate(result.text, "limit=$limit")
        }
    }

    @Test
    fun `a full capture of emoji text is well formed`() {
        // The real path: a 2 KB cap over a screen full of emoji and text, cut at the default
        // limit rather than a synthetic one.
        val raw = ("\uD83D\uDE00" + "x").repeat(1_000)
        val result = ScreenText.normalise(raw)

        assertEquals(ScreenText.DEFAULT_LIMIT, result.text.length)
        assertTrue(result.truncated)
        assertNoLoneSurrogate(result.text, "default limit")
    }

    @Test
    fun `a limit smaller than the first pair returns nothing rather than half of it`() {
        val result = ScreenText.normalise("\uD83D\uDE00", limit = 1)

        assertEquals("", result.text)
        assertTrue(result.truncated)
    }

    /** Fails with the index of the first surrogate that has no other half. */
    private fun assertNoLoneSurrogate(
        text: String,
        where: String,
    ) {
        var index = 0
        while (index < text.length) {
            val char = text[index]
            if (Character.isHighSurrogate(char)) {
                val paired = index + 1 < text.length && Character.isLowSurrogate(text[index + 1])
                assertTrue("$where: high surrogate at $index has no low half", paired)
                index += 2
            } else {
                assertFalse("$where: lone low surrogate at $index", Character.isLowSurrogate(char))
                index += 1
            }
        }
    }
}
