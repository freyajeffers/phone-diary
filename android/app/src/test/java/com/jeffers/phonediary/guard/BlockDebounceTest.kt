package com.jeffers.phonediary.guard

import com.jeffers.phonediary.data.BlockDebounce
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R12-A1-07, the half that needs no device: a relaunch burst belongs to one app.
 *
 * The bypass this closes was two lines long. A single `lastBlockAtMillis` scalar meant any
 * block inside 1.2 seconds suppressed the *next* block whoever asked for it, so a child
 * whose budget ran out in a browser and, one second later, in a game, saw the block screen
 * for the browser and nothing at all for the game.
 */
class BlockDebounceTest {
    @Test
    fun `a second app inside the window is still blocked`() {
        val debounce = BlockDebounce()
        assertTrue("the first app is always admitted", debounce.admit("com.android.chrome", 1_000L))
        assertTrue(
            "a different app's block is a different question",
            debounce.admit("com.android.game", 1_100L),
        )
    }

    @Test
    fun `the same app's relaunch burst is swallowed once`() {
        val debounce = BlockDebounce()
        assertTrue(debounce.admit("com.android.chrome", 1_000L))
        assertFalse("a relaunch 100ms later must not reopen the screen", debounce.admit("com.android.chrome", 1_100L))
        assertFalse(debounce.admit("com.android.chrome", 1_000L + BlockDebounce.DEFAULT_WINDOW_MILLIS - 1))
    }

    @Test
    fun `a real retry after the window lands`() {
        val debounce = BlockDebounce()
        assertTrue(debounce.admit("com.android.chrome", 1_000L))
        assertTrue(debounce.admit("com.android.chrome", 1_000L + BlockDebounce.DEFAULT_WINDOW_MILLIS))
    }

    @Test
    fun `each app keeps its own window`() {
        val debounce = BlockDebounce()
        assertTrue(debounce.admit("a", 1_000L))
        assertTrue(debounce.admit("b", 1_000L))
        assertFalse(debounce.admit("a", 1_500L))
        assertFalse(debounce.admit("b", 1_500L))
        assertTrue(debounce.admit("a", 2_500L))
        assertTrue(
            "b's window ended at its own start, not a's",
            debounce.admit("b", 2_500L),
        )
    }

    @Test
    fun `a window that has passed is forgotten, so the map cannot grow all day`() {
        val debounce = BlockDebounce()
        repeat(200) { index -> assertTrue(debounce.admit("app$index", 1_000L)) }
        assertEquals(200, debounce.trackedPackages().size)
        // A minute later nothing in that burst is inside a 1.2 second window any more.
        debounce.admit("later", 61_000L)
        assertEquals(setOf("later"), debounce.trackedPackages())
    }
}
