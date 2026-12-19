package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingCodeTest {
    @Test
    fun `typing in lowercase and with a dash still works`() {
        assertEquals("ABCD2345", PairingCode.normalize("abcd-2345"))
        assertEquals("ABCD2345", PairingCode.normalize("  ABCD 2345 "))
        assertTrue(PairingCode.toSendable("abcd-2345") != null)
        assertEquals("ABCD2345", PairingCode.toSendable("abcd 2345"))
    }

    @Test
    fun `ambiguous glyphs are rejected rather than guessed at`() {
        // The server's alphabet excludes I, O, 0, 1 precisely so this cannot
        // happen; if one arrives, the parent misread the screen.
        assertFalse(PairingCode.toSendable("ABCDI234") != null)
        assertFalse(PairingCode.toSendable("ABCDO234") != null)
        assertFalse(PairingCode.toSendable("ABCD0234") != null)
        assertFalse(PairingCode.toSendable("ABCD1234") != null)
    }

    @Test
    fun `wrong length is not sendable`() {
        assertNull(PairingCode.toSendable("ABCD234"))
        assertNull(PairingCode.toSendable("ABCD23456"))
        assertNull(PairingCode.toSendable(""))
    }

    @Test
    fun `display groups the code in fours`() {
        assertEquals("ABCD-2345", PairingCode.format("abcd2345"))
        assertEquals("ABC", PairingCode.format("abc"))
    }

    // ------------------------------------------------------------ diagnosing a code (T20)

    @Test
    fun `an empty field says nothing, because nothing is wrong yet`() {
        val diagnosis = PairingCode.diagnose("")

        assertNull(diagnosis.code)
        assertEquals("", diagnosis.sentence)
        assertFalse("an empty field must not be shown as wrong", diagnosis.isProblem)
        // Whitespace is not typing either: a field holding a space is still waiting.
        assertEquals(diagnosis, PairingCode.diagnose("   "))
    }

    @Test
    fun `a complete code says what it is about to do`() {
        val diagnosis = PairingCode.diagnose("abcd-2345")

        assertEquals("ABCD2345", diagnosis.code)
        assertEquals("Will pair with ABCD-2345.", diagnosis.sentence)
        assertFalse(diagnosis.isProblem)
    }

    @Test
    fun `a code that is not finished asks for the rest of it`() {
        val diagnosis = PairingCode.diagnose("ABCD")

        assertNull(diagnosis.code)
        assertTrue(diagnosis.isProblem)
        assertTrue("the sentence must say how long a code is: ${diagnosis.sentence}", diagnosis.sentence.contains("8 characters"))
        assertTrue("and that the answer is more typing: ${diagnosis.sentence}", diagnosis.sentence.contains("not complete"))
    }

    @Test
    fun `a code pasted inside a message is carved out and the rest dropped`() {
        // The alphabet is the filter: words cannot be codes because they contain I or O.
        assertEquals("ABCD2345", PairingCode.carve("Hi, here is the code: ABCD-2345 thanks!"))
        assertEquals("ABCD2345", PairingCode.carve("use ABCD2345 before 6pm"))
        assertEquals("ABCD2345", PairingCode.toSendable("Hi, here is the code: ABCD-2345 thanks!"))
        assertEquals("ABCD2345", PairingCode.toSendable("phonediary://pair?code=ABCD2345&from=sms"))
    }

    @Test
    fun `a message with no code, or two different codes, is not carved`() {
        assertEquals("", PairingCode.carve("send the O code to my phone please"))
        // Two candidates is ambiguous: guessing one would spend the wrong attempt.
        assertEquals("", PairingCode.carve("old code ABCD2345, new code EFGH6789"))
    }

    @Test
    fun `ordinary words and URLs are not carved out as codes`() {
        // TRANSFER, DATABASE and CALENDAR are eight valid symbols each: a code among
        // text must carry a digit (or be the whole input) to be taken.
        assertEquals("", PairingCode.carve("please transfer the files"))
        assertEquals("", PairingCode.carve("https://portal.example/r"))
        assertEquals("", PairingCode.carve("send me ABCDEFGH please"))
        assertNull(PairingCode.toSendable("please transfer the files"))
        // A whole code-shaped word on its own is still taken, as it always was.
        assertEquals("ABCDEFGH", PairingCode.toSendable("ABCDEFGH"))
    }

    @Test
    fun `a pasted message is stripped to the code in it, but a code is left as typed`() {
        assertEquals(
            "ABCD2345",
            PairingCode.stripToCode("Hi, here is the code: ABCD-2345 thanks!"),
        )
        // Already one code: the separators stay where the parent's eye left them.
        assertEquals("ABCD-2345", PairingCode.stripToCode("ABCD-2345"))
        // Nothing to strip, or nothing found: the field keeps what was typed.
        assertEquals("ABCD", PairingCode.stripToCode("ABCD"))
        assertEquals("old ABCD2345 new EFGH6789", PairingCode.stripToCode("old ABCD2345 new EFGH6789"))
    }

    @Test
    fun `carving a message says what was found and that the rest is ignored`() {
        val diagnosis = PairingCode.diagnose("Hi, here is the code: ABCD-2345 thanks!")

        assertEquals("ABCD2345", diagnosis.code)
        assertEquals("Found ABCD-2345 in what was pasted. The rest is ignored.", diagnosis.sentence)
    }

    @Test
    fun `a pasted line is called too long rather than invalid`() {
        val diagnosis = PairingCode.diagnose("ABCD2345XYZ")

        assertNull(diagnosis.code)
        assertTrue(diagnosis.isProblem)
        assertTrue("the length is the problem: ${diagnosis.sentence}", diagnosis.sentence.contains("longer than a pairing code"))
    }

    @Test
    fun `a whole paragraph is too long, not wrong at some character`() {
        // The glyph scan runs only over something the length of a code, so the position in
        // the sentence is always a position a code has. A pasted sentence that happens to
        // contain an O is a line that is too long; naming its ninth character would be a
        // true sentence about the wrong problem.
        val diagnosis = PairingCode.diagnose("send the O code to my phone please")

        assertEquals("That is longer than a pairing code — 8 characters, like ABCD-EFGH.", diagnosis.sentence)
    }

    @Test
    fun `a digit one names the character and the letter it probably was`() {
        // The alphabet has no 1, and the letter in that position is nearly always L.
        // Naming the position is the difference between a sentence a parent can act on
        // and one that makes her re-read all eight characters.
        val diagnosis = PairingCode.diagnose("AB1D2345")

        assertNull(diagnosis.code)
        assertEquals(
            "Codes never use the digit 1. The 3rd character is probably the letter L.",
            diagnosis.sentence,
        )
    }

    @Test
    fun `an uppercase i is read as the l it was meant to be`() {
        assertEquals(
            "Codes never use the letter I. The 2nd character is probably the letter L.",
            PairingCode.diagnose("aIcd2345").sentence,
        )
    }

    @Test
    fun `a glyph with no likely letter points at the position instead of guessing`() {
        // O and 0 are both absent from the alphabet, so there is no letter to suggest:
        // guessing one would send a parent looking for a character that is not on the
        // parent's screen either.
        assertEquals(
            "Codes never use the letter O. Check the 5th character against the parent's screen.",
            PairingCode.diagnose("ABCDO345").sentence,
        )
        assertEquals(
            "Codes never use the digit 0. Check the 6th character against the parent's screen.",
            PairingCode.diagnose("ABCDE045").sentence,
        )
    }

    @Test
    fun `only the alphabet's own gaps are called impossible`() {
        // Derived from what the alphabet accepts, not listed: if the server ever moves a
        // glyph, the field has to stop calling it impossible. A hardcoded list of four
        // would keep saying it and send a parent hunting for a character that is fine.
        val gaps = setOf('I', 'O', '0', '1')

        for (glyph in ('A'..'Z') + ('0'..'9')) {
            val sentence = PairingCode.diagnose("ABCD234$glyph").sentence
            assertEquals(
                "$glyph: $sentence",
                glyph in gaps,
                sentence.startsWith("Codes never use"),
            )
        }
    }

    @Test
    fun `characters that are not alphanumeric leave nothing to pair with`() {
        val diagnosis = PairingCode.diagnose("!!! ???")

        assertNull(diagnosis.code)
        assertEquals("That isn't a pairing code — 8 characters, like ABCD-EFGH.", diagnosis.sentence)
    }

    @Test
    fun `the whole invite link is read for the code inside it`() {
        val diagnosis = PairingCode.diagnose("  phonediary://pair?code=abcd-2345  ")

        assertEquals("ABCD2345", diagnosis.code)
        assertTrue(diagnosis.fromLink)
        assertFalse(diagnosis.isProblem)
        assertEquals("Code taken from that link. Will pair with ABCD-2345.", diagnosis.sentence)
    }

    @Test
    fun `a link with no code in it is a broken link, not a long code`() {
        val diagnosis = PairingCode.diagnose("phonediary://pair")

        assertNull(diagnosis.code)
        assertEquals(
            "That link didn't carry a pairing code. Ask the parent to send it again.",
            diagnosis.sentence,
        )
    }

    @Test
    fun `every answer a person can reach carries a sentence`() {
        // The field is only useful if there is always something to read under it: the
        // generic "invalid code" this replaces was reached by typing anything at all.
        val inputs =
            listOf(
                "A",
                "ABCD",
                "ABCD2345X",
                "AB1D2345",
                "ABCDO345",
                "!!!",
                "phonediary://pair",
                "phonediary://pair?code=ABCD2345",
                "ABCD2345",
            )

        for (input in inputs) {
            val diagnosis = PairingCode.diagnose(input)
            assertTrue("$input needs a sentence, got none", diagnosis.sentence.isNotBlank())
            if (diagnosis.code == null) {
                assertTrue("$input cannot pair, so it must be marked wrong", diagnosis.isProblem)
            }
        }
    }

    @Test
    fun `the field's hint describes the codes this parser actually accepts`() {
        // `diagnose` only speaks once something is wrong, so a parent looking at an empty
        // field is told nothing about the shape of a code. The hint is that sentence, and it
        // is held here against the parser rather than against the prose it copies: every
        // glyph it names as impossible must be refused, and one it does not name must pass.
        assertTrue(
            "the hint says how long a code is",
            PairingCode.hint.contains("${PairingCode.LENGTH} characters"),
        )
        listOf('I', 'O', '0', '1').forEach { glyph ->
            assertTrue(
                "the hint names $glyph, so it must appear in it",
                PairingCode.hint.contains(glyph),
            )
            assertFalse(
                "the hint says $glyph is never used, so a full-length code must not accept it",
                PairingCode.toSendable("ABCDEFG$glyph") != null,
            )
        }
        listOf('A', 'L', '9').forEach { glyph ->
            assertTrue(
                "the hint does not name $glyph, so a code carrying it must still pair",
                PairingCode.toSendable("ABCDEFG$glyph") != null,
            )
        }
    }
}
