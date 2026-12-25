package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T20: the reason behind each diagnosis, and the guarantee that the reason and the
 * sentence agree.
 *
 * [PairingCode.diagnose] is what the field shows under the parent's code, so each rejection
 * has to be a named case and not a generic "invalid": the parent can act on "that character
 * is probably an L", on "that link has no code", and on "that is not a pairing link" in
 * three different ways. These tests pin the case, not just the words, and they pin the one
 * invariant the whole type rests on: a diagnosis carries a code exactly when it is [Reason.Valid].
 */
class PairingDiagnosisTest {
    private fun diagnosis(input: String) = PairingCode.diagnose(input)

    @Test
    fun `every reason is reachable from one input each`() {
        val cases =
            mapOf(
                Reason.Empty to "",
                Reason.Malformed to "!!! ???",
                Reason.MissingCode to "phonediary://pair",
                Reason.WrongSchemeHost to "intent://pair",
                Reason.TooShort to "ABCD",
                Reason.TooLong to "ABCD2345XYZ",
                Reason.InvalidGlyph to "AB1D2345",
                Reason.Valid to "abcd-2345",
            )

        for ((expected, input) in cases) {
            val diagnosis = diagnosis(input)
            assertEquals("$input should be $expected", expected, diagnosis.reason)
        }
    }

    @Test
    fun `an untouched field is quiet and is not a problem`() {
        val diagnosis = diagnosis("")

        assertNull(diagnosis.code)
        assertEquals("", diagnosis.sentence)
        assertFalse(diagnosis.isProblem)
        assertEquals(Reason.Empty, diagnosis.reason)
        // Whitespace is not typing either.
        assertEquals(diagnosis, diagnosis("   "))
    }

    @Test
    fun `a complete code is valid and says what will happen`() {
        val diagnosis = diagnosis("abcd-2345")

        assertEquals("ABCD2345", diagnosis.code)
        assertEquals("Will pair with ABCD-2345.", diagnosis.sentence)
        assertFalse(diagnosis.isProblem)
        assertEquals(Reason.Valid, diagnosis.reason)
    }

    @Test
    fun `a code carved out of a paste is valid and says the rest was ignored`() {
        val diagnosis = diagnosis("Hi, here is the code: ABCD-2345 thanks!")

        assertEquals("ABCD2345", diagnosis.code)
        assertEquals("Found ABCD-2345 in what was pasted. The rest is ignored.", diagnosis.sentence)
        assertEquals(Reason.Valid, diagnosis.reason)
        assertFalse(diagnosis.fromLink)
    }

    @Test
    fun `a link is valid and says the code came from it`() {
        val diagnosis = diagnosis("phonediary://pair?code=abcd-2345")

        assertEquals("ABCD2345", diagnosis.code)
        assertEquals("Code taken from that link. Will pair with ABCD-2345.", diagnosis.sentence)
        assertEquals(Reason.Valid, diagnosis.reason)
        assertTrue(diagnosis.fromLink)
    }

    @Test
    fun `a portal link reads the same code as the app's own`() {
        val diagnosis = diagnosis("https://portal.example/join?code=ABCD2345")

        assertEquals("ABCD2345", diagnosis.code)
        assertEquals(Reason.Valid, diagnosis.reason)
        assertEquals(PairingCode.fromUri("https://portal.example/join?code=ABCD2345"), diagnosis.code)
    }

    @Test
    fun `a phonediary link on another host still reads its code when there is one`() {
        // The code is the credential; the host only decides which screen a link opens. The
        // strict mode in PairingUri is what an incoming intent uses, and it refuses this host.
        val diagnosis = diagnosis("phonediary://other?code=ABCD2345")

        assertEquals("ABCD2345", diagnosis.code)
        assertEquals(Reason.Valid, diagnosis.reason)
        assertTrue(diagnosis.fromLink)
    }

    @Test
    fun `a short input asks for the rest of the code`() {
        val diagnosis = diagnosis("ABCD")

        assertNull(diagnosis.code)
        assertTrue(diagnosis.isProblem)
        assertEquals(Reason.TooShort, diagnosis.reason)
        assertTrue(diagnosis.sentence.contains("not complete"))
        assertTrue(diagnosis.sentence.contains("8 characters"))
    }

    @Test
    fun `a long input is called too long rather than invalid`() {
        val diagnosis = diagnosis("ABCD2345XYZ")

        assertNull(diagnosis.code)
        assertTrue(diagnosis.isProblem)
        assertEquals(Reason.TooLong, diagnosis.reason)
        assertTrue(diagnosis.sentence.contains("longer than a pairing code"))
    }

    @Test
    fun `each impossible glyph is named by position, with L only for the ones it replaces`() {
        val gaps = setOf('I', 'O', '0', '1')
        for (glyph in ('A'..'Z') + ('0'..'9')) {
            val diagnosis = diagnosis("ABCD234$glyph")
            assertEquals(
                "$glyph should be an invalid glyph",
                glyph in gaps,
                diagnosis.reason == Reason.InvalidGlyph,
            )
            if (glyph in gaps) {
                assertNull(diagnosis.code)
                assertTrue(diagnosis.isProblem)
            }
        }
        // The two lookalikes get a suggestion; O and 0 get a position to re-read instead.
        assertEquals(
            "Codes never use the digit 1. The 3rd character is probably the letter L.",
            diagnosis("AB1D2345").sentence,
        )
        assertEquals(
            "Codes never use the letter I. The 2nd character is probably the letter L.",
            diagnosis("aIcd2345").sentence,
        )
        assertEquals(
            "Codes never use the letter O. Check the 5th character against the parent's screen.",
            diagnosis("ABCDO345").sentence,
        )
    }

    @Test
    fun `text with no code and no link is malformed, not too long`() {
        val diagnosis = diagnosis("!!! ???")

        assertNull(diagnosis.code)
        assertTrue(diagnosis.isProblem)
        assertEquals(Reason.Malformed, diagnosis.reason)
        assertEquals("That isn't a pairing code — 8 characters, like ABCD-EFGH.", diagnosis.sentence)
    }

    @Test
    fun `a link with no code is a missing code, not a long paste`() {
        for (input in listOf("phonediary://pair", "https://portal.example/r", "phonediary://pair?from=portal")) {
            val diagnosis = diagnosis(input)

            assertNull(diagnosis.code)
            assertTrue(diagnosis.isProblem)
            assertEquals(Reason.MissingCode, diagnosis.reason)
            assertEquals(
                "That link didn't carry a pairing code. Ask the parent to send it again.",
                diagnosis.sentence,
            )
        }
    }

    @Test
    fun `a link that is not a pairing link says so, and a wrong host without a code does too`() {
        for (input in listOf("intent://pair#Intent;scheme=phonediary", "ftp://host/file", "phonediary://other")) {
            val diagnosis = diagnosis(input)

            assertNull(diagnosis.code)
            assertTrue(diagnosis.isProblem)
            assertEquals(Reason.WrongSchemeHost, diagnosis.reason)
            assertTrue(diagnosis.sentence.contains("isn't a Phone Diary link"))
        }
    }

    @Test
    fun `a link with a damaged code names the damage rather than the link`() {
        val glyph = diagnosis("phonediary://pair?code=ABCDO234")
        assertEquals(Reason.InvalidGlyph, glyph.reason)
        assertNull(glyph.code)
        assertTrue(glyph.sentence.contains("letter O"))

        val short = diagnosis("phonediary://pair?code=ABCD234")
        assertEquals(Reason.TooShort, short.reason)
        assertNull(short.code)

        val long = diagnosis("phonediary://pair?code=ABCD2345XYZ")
        assertEquals(Reason.TooLong, long.reason)
        assertNull(long.code)
    }

    @Test
    fun `a link inside a sentence is read for its code and ignores the words after it`() {
        // The URL token stops at the space, so the words after the link do not fold into the
        // code and call a good link too long.
        val diagnosis = diagnosis("here is phonediary://pair?code=ABCD2345, thanks")

        assertEquals("ABCD2345", diagnosis.code)
        assertEquals(Reason.Valid, diagnosis.reason)
    }

    @Test
    fun `a diagnosis carries a code exactly when it is valid`() {
        val inputs =
            listOf(
                "",
                "   ",
                "!!!",
                "ABCD",
                "ABCD2345XYZ",
                "AB1D2345",
                "phonediary://pair",
                "phonediary://pair?code=ABCDO234",
                "intent://pair",
                "abcd-2345",
                "Hi, here is the code: ABCD-2345 thanks!",
                "phonediary://pair?code=ABCD2345",
            )

        for (input in inputs) {
            val diagnosis = diagnosis(input)
            assertEquals(
                "$input: reason and code disagree",
                diagnosis.code != null,
                diagnosis.reason == Reason.Valid,
            )
            if (diagnosis.code != null) {
                assertNotNull(diagnosis.code)
            } else if (diagnosis.reason != Reason.Empty) {
                // An untouched field is the one empty diagnosis that is not a problem.
                assertTrue("$input should be marked wrong", diagnosis.isProblem)
            }
        }
    }

    @Test
    fun `the parser and the field agree on every link they both read`() {
        val links =
            listOf(
                "phonediary://pair?code=ABCD2345",
                "phonediary://pair?code=abcd-2345",
                "https://portal.example/join?code=ABCD2345",
                "?code=ABCD2345",
                "code=ABCD2345",
                "phonediary://pair?from=portal&code=ABCD2345#step-2",
                "see this: phonediary://pair?code=ABCD2345 thanks",
            )

        for (link in links) {
            val diagnosis = diagnosis(link)
            assertNotNull("$link should read a code", diagnosis.code)
            assertEquals(diagnosis.code, PairingCode.fromUri(link))
        }
    }
}
