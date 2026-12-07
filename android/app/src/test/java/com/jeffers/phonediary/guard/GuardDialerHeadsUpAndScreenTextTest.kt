package com.jeffers.phonediary.guard

import com.jeffers.phonediary.data.PauseScope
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
 * each card promised is repeated here. The third (`T60`) is new: an accessibility tree says
 * the same thing twice, and a capture that ended mid-emoji was not a valid string.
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

    // --- T60: a tree that repeats itself is stored once -------------------------

    @Test
    fun `a button that spells its label twice contributes it once`() {
        // The commonest duplicate in a real tree: a clickable node often carries the same
        // words in both `text` and `contentDescription`, which the walk appends back to back.
        val gathered = ScreenText.Gatherer()
        gathered.append("Call Mum")
        gathered.append("Call Mum")

        assertEquals("Call Mum", ScreenText.normalise(gathered.toString()).text)
    }

    @Test
    fun `a row that repeats its child's title is read once`() {
        // A list row's container usually repeats the title its child already published, and
        // the screen root repeats the section heading above it.
        val gathered = ScreenText.Gatherer()
        gathered.append("Mum")
        gathered.append("Mum")
        gathered.append("today at 7pm")
        gathered.append("today at 7pm")

        assertEquals("Mum today at 7pm", ScreenText.normalise(gathered.toString()).text)
    }

    @Test
    fun `the same words apart are not a duplicate`() {
        // Two people in a group chat can both be called "Mum", and a message can repeat a
        // word. Only the value appended immediately before this one is a duplicate.
        val gathered = ScreenText.Gatherer()
        gathered.append("Mum")
        gathered.append("today at 7pm")
        gathered.append("Mum")

        assertEquals("Mum today at 7pm Mum", ScreenText.normalise(gathered.toString()).text)
    }

    @Test
    fun `padding and newlines do not make a second label`() {
        val gathered = ScreenText.Gatherer()
        gathered.append("Mum ")
        gathered.append(" Mum\n")

        assertEquals("Mum", ScreenText.normalise(gathered.toString()).text)
    }

    @Test
    fun `blank nodes do not open a gap in the capture`() {
        // A node with no text is not a separator. A non-breaking space is what a widget
        // puts where a screen reader expects a pause, and it is still not content.
        val gathered = ScreenText.Gatherer()
        gathered.append(null)
        gathered.append("")
        gathered.append("   ")
        gathered.append("\u00A0")

        assertTrue(gathered.isEmpty)
        assertEquals("", ScreenText.normalise(gathered.toString()).text)
    }

    @Test
    fun `the buffer reports itself full so the walk can stop`() {
        // The walk returns on `isFull`; if that never turned true it would traverse a whole
        // tree whose text it is going to throw away.
        assertFalse(ScreenText.Gatherer(limit = 5).isFull)

        val gathered = ScreenText.Gatherer(limit = 5)
        gathered.append("abcdef")

        assertTrue(gathered.isFull)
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
