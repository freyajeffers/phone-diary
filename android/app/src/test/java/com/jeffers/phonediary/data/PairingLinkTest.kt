package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Reading a `phonediary://pair?code=…` link, which is how a parent hands a code over (T28).
 *
 * The parser is separate from the Android intent on purpose: a link has to be readable in a
 * plain unit test, where `android.net.Uri` is a stub that answers null, and a whole class of
 * bugs (a fragment swallowing the code, a query value with a dash in it) would otherwise only
 * appear on a handset.
 */
class PairingLinkTest {
    @Test
    fun `the link the portal hands over carries the code`() {
        assertEquals("ABCD2345", PairingCode.fromUri("phonediary://pair?code=ABCD2345"))
    }

    @Test
    fun `case, separators, fragments and other parameters do not matter`() {
        // A link is written by a server and then forwarded through whatever the family uses:
        // a browser that appends `?from=`, a mail client that keeps the fragment, a parent
        // who retypes it in lowercase. None of that changes which code was handed over.
        assertEquals("ABCD2345", PairingCode.fromUri("phonediary://pair?code=abcd-2345"))
        assertEquals("ABCD2345", PairingCode.fromUri("phonediary://pair?from=portal&code=ABCD2345"))
        assertEquals("ABCD2345", PairingCode.fromUri("phonediary://pair?code=ABCD2345#step-2"))
        assertEquals("ABCD2345", PairingCode.fromUri("phonediary://pair?code=abcd2345"))
    }

    @Test
    fun `a query pasted without its scheme still reads`() {
        assertEquals("ABCD2345", PairingCode.fromUri("?code=ABCD2345"))
        assertEquals("ABCD2345", PairingCode.fromUri("code=ABCD2345"))
    }

    @Test
    fun `a link carrying nothing usable pre-fills nothing`() {
        // Pre-filling a damaged code would leave the field holding something that can never
        // pair, with the setup screen behind it already being the place to type one by hand.
        assertNull(PairingCode.fromUri(""))
        assertNull(PairingCode.fromUri("phonediary://pair"))
        assertNull(PairingCode.fromUri("phonediary://pair?code="))
        assertNull(PairingCode.fromUri("phonediary://pair?code=ABCD234"))
        assertNull(PairingCode.fromUri("phonediary://pair?code=ABCDO234"))
        assertNull(PairingCode.fromUri("https://portal.example/f/1/devices"))
    }

    @Test
    fun `the code is whatever the parameter holds, not what the host says`() {
        // The host only decides which screen a link opens. A code is a code wherever it was
        // written, so a portal that sends its own URL — or a parent forwarding the message —
        // still fills the field, and the consent tick remains the only way to use it.
        assertEquals("ABCD2345", PairingCode.fromUri("https://portal.example/join?code=ABCD2345"))
    }
}
