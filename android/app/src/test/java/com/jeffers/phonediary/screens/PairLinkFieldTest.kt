package com.jeffers.phonediary.screens

import com.jeffers.phonediary.data.PairLinkRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a link does to the field (T28), without the screen.
 *
 * The screen applies this on a cold start and again on every new intent; this pins the
 * three outcomes — no request leaves the field alone, a code fills it and clears the
 * refusal and the tab, and a refusal keeps whatever was typed and shows its sentence.
 */
class PairLinkFieldTest {
    private val typed =
        PairLinkField(
            code = "ABCD2345",
            refusal = "A square was read and refused",
            recoveryTab = true,
        )

    @Test
    fun `no request leaves the field exactly as it was`() {
        assertEquals(typed, applyPairLink(null, typed))
    }

    @Test
    fun `a code fills the field, leaves Pair and clears the refusal`() {
        val field = applyPairLink(PairLinkRequest(code = "ABCDEF23"), typed)
        assertEquals("ABCDEF23", field.code)
        assertEquals("", field.refusal)
        assertFalse(field.recoveryTab)
    }

    @Test
    fun `a refusal keeps the typed code and the tab and shows its sentence`() {
        val field = applyPairLink(PairLinkRequest(message = "That is not this app's link."), typed)
        assertEquals("ABCD2345", field.code)
        assertEquals("That is not this app's link.", field.refusal)
        assertTrue(field.recoveryTab)
    }

    @Test
    fun `a refusal on an empty field leaves it empty rather than inventing a code`() {
        val field = applyPairLink(PairLinkRequest(message = "That link carried no code."), PairLinkField("", "", false))
        assertEquals("", field.code)
        assertEquals("That link carried no code.", field.refusal)
        assertFalse(field.recoveryTab)
    }
}
