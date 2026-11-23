package com.jeffers.phonediary.guard

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The block screen is quoted back to a parent ("it said the limit was 1 minutes"), so the
 * sentence has to be language, not a format string with a number dropped into it.
 */
class LimitTextTest {

    @Test
    fun `one minute is singular`() {
        assertEquals("1 minute", minutesText(1))
    }

    @Test
    fun `other counts are plural`() {
        assertEquals("0 minutes", minutesText(0))
        assertEquals("2 minutes", minutesText(2))
        assertEquals("90 minutes", minutesText(90))
    }

    @Test
    fun `a partial minute is shown as one, not zero`() {
        assertEquals(1, wholeMinutes(30))
        assertEquals(1, wholeMinutes(59))
        assertEquals(2, wholeMinutes(120))
    }

    @Test
    fun `no usage is zero, not one`() {
        assertEquals(0, wholeMinutes(0))
    }
}
