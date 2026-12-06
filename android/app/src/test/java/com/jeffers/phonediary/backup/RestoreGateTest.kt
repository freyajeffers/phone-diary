package com.jeffers.phonediary.backup

import com.jeffers.phonediary.data.ApiException
import com.jeffers.phonediary.data.ErrorText
import com.jeffers.phonediary.data.PersonFacing
import com.jeffers.phonediary.data.PhoneDiaryApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The gate in front of a restore code (T44).
 *
 * A restore code is longer than a pairing code and drawn from the same alphabet, and it is
 * typed by the same parent reading it off the same kind of screen — so the normalisation is
 * the pairing code's rather than a second copy of it.
 *
 * The length check matters more than it looks: it is decided before the first call, so a code
 * that has lost a character is refused with a sentence about the code instead of spending a
 * round trip to be told the server has never heard of it.
 */
class RestoreGateTest {
    /**
     * A client whose address nothing listens on. Every case below is decided before it is
     * used, and the one that is not proves the difference: it fails as a connection refusal
     * rather than as a bad code.
     */
    private fun gate() = RestoreGate(PhoneDiaryApi("http://127.0.0.1:9", "not-a-key"))

    @Test
    fun `a code is normalised the way a pairing code is`() {
        // Spaces, dashes and lowercase are what a phone keyboard and a parent's handwriting
        // add; both codes are read off a screen and typed into the same field.
        assertEquals("ABCDEFGHJK", RestoreGate.normalize(" ab-cd efgh jk "))
        assertEquals("ABCDEFGHJK", RestoreGate.normalize("abcde-fghjk"))
        // Letters outside the Latin alphabet are removed rather than kept: the server hashes
        // what it is sent, so an accent that survived would be a code that can never match.
        assertEquals("ABCDEFGHJK", RestoreGate.normalize("ABCDéEFGHJ K"))
    }

    @Test
    fun `a code of the wrong length is refused before the server is named`() {
        val failure = gate().consume("ABCDEFGHJ", sha256 = "abc").exceptionOrNull()

        assertTrue("a short code must not become a network call", failure is RestoreGate.CodeUnusable)
        assertEquals(
            "A restore code is 10 characters and is read off the portal. " +
                "Check it against the screen and try again.",
            failure?.message,
        )
    }

    @Test
    fun `an empty field is a refusal with a sentence, not a crash`() {
        val failure = gate().consume("", null).exceptionOrNull()

        assertTrue(failure is RestoreGate.CodeUnusable)
        assertTrue(failure?.message.orEmpty().isNotBlank())
    }

    @Test
    fun `the refusal reaches the screen exactly as the gate wrote it`() {
        // The gate's sentence is the whole answer: ErrorText must not replace it with "the
        // backup wasn't restored", which names nothing and offers no action.
        val failure = gate().consume("TOO-SHORT", null).exceptionOrNull()

        assertTrue(failure is PersonFacing)
        assertEquals(failure?.message, ErrorText.forRestore(failure))
    }

    @Test
    fun `a well-formed code is allowed through to the server`() {
        // The failure that comes back is the connection's, not the code's. This is the one
        // test here that reaches the network — deliberately, because "the gate passed it on"
        // is only true if something downstream was actually tried.
        val failure = gate().consume("ABCDEFGHJK", null).exceptionOrNull()

        assertFalse("a ten-character code must not be refused locally", failure is RestoreGate.CodeUnusable)
        assertTrue("the failure should be the connection, not the code", failure is ApiException)
    }
}
