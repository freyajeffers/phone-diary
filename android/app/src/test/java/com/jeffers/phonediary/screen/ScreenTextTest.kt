package com.jeffers.phonediary.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The cap is the difference between a line of context and a transcript of
 * someone's afternoon, so it is pinned here rather than trusted.
 */
class ScreenTextTest {
    @Test
    fun `whitespace is collapsed and trimmed`() {
        val result = ScreenText.normalise("  Mum\n\ntoday   at 7pm \t ok  ")
        assertEquals("Mum today at 7pm ok", result.text)
        assertFalse(result.truncated)
    }

    @Test
    fun `text longer than the limit is cut and marked`() {
        val result = ScreenText.normalise("a".repeat(ScreenText.DEFAULT_LIMIT + 500))
        assertEquals(ScreenText.DEFAULT_LIMIT, result.text.length)
        assertTrue(result.truncated)
    }

    @Test
    fun `cutAt never leaves a lone high surrogate`() {
        val emoji = "x".repeat(ScreenText.DEFAULT_LIMIT - 1) + "😀" + "tail"
        val result = ScreenText.normalise(emoji)
        assertTrue(result.truncated)
        assertFalse(result.text.last().isHighSurrogate())
        assertTrue(result.text.toCharArray().none { it.isLowSurrogate() && (it == result.text.firstOrNull()) })
    }

    @Test
    fun `empty input stays empty`() {
        assertEquals("", ScreenText.normalise("   \n  ").text)
    }

    @Test
    fun `a blocked package is recognised before any read`() {
        assertTrue(ScreenText.isBlocked("com.example.secret", setOf("com.example.secret")))
        assertFalse(ScreenText.isBlocked("com.example.chat", setOf("com.example.secret")))
    }
}
