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
        assertTrue(PairingCode.isValid("abcd-2345"))
        assertEquals("ABCD2345", PairingCode.toSendable("abcd 2345"))
    }

    @Test
    fun `ambiguous glyphs are rejected rather than guessed at`() {
        // The server's alphabet excludes I, O, 0, 1 precisely so this cannot
        // happen; if one arrives, the parent misread the screen.
        assertFalse(PairingCode.isValid("ABCDI234"))
        assertFalse(PairingCode.isValid("ABCDO234"))
        assertFalse(PairingCode.isValid("ABCD0234"))
        assertFalse(PairingCode.isValid("ABCD1234"))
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
}
