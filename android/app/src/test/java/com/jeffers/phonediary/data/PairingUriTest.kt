package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The URI reader itself, separate from the sentences [PairingCode.diagnose] builds.
 *
 * The parser is where a link is decided — which part is the scheme, which is the host,
 * whether a `code` parameter is there and whether its value is a code — so it gets its own
 * table, including the two policies: the code field reads any link that carries a usable
 * code, while a deep link must be this app's own `phonediary://pair`.
 */
class PairingUriTest {
    private fun valid(raw: String): PairingLink.Valid = PairingUri.parse(raw) as PairingLink.Valid

    @Test
    fun `the app's own link reads its code and its host`() {
        val link = valid("phonediary://pair?code=ABCD2345")

        assertEquals("ABCD2345", link.code)
        assertEquals(PairingUri.SCHEME, link.scheme)
        assertEquals(PairingUri.HOST, link.host)
    }

    @Test
    fun `separators, case, fragments and other parameters do not change the code`() {
        assertEquals("ABCD2345", valid("phonediary://pair?code=abcd-2345").code)
        assertEquals("ABCD2345", valid("phonediary://pair?from=portal&code=ABCD2345").code)
        assertEquals("ABCD2345", valid("phonediary://pair?code=ABCD2345#step-2").code)
        assertEquals("ABCD2345", valid("phonediary://pair?code=abcd2345").code)
        assertEquals("ABCD2345", valid("phonediary://pair?code=ABCD2345&from=sms").code)
    }

    @Test
    fun `a query pasted without its scheme still reads`() {
        assertEquals("ABCD2345", valid("?code=ABCD2345").code)
        assertEquals("ABCD2345", valid("code=ABCD2345").code)
        assertEquals("ABCD2345", valid("CODE=ABCD2345").code)
    }

    @Test
    fun `a portal URL reads the code even though the host is not this app's`() {
        // The lenient policy: a parent forwards the portal's link, and the code is the same
        // code. The strict policy below is what an incoming intent uses.
        val link = valid("https://portal.example/join?code=ABCD2345")

        assertEquals("ABCD2345", link.code)
        assertEquals("portal.example", link.host)
    }

    @Test
    fun `a URL in a sentence stops at the space, not at the end of the sentence`() {
        // The whole rest of the sentence folded into the query would make a good link too
        // long; the URL token is the link, and the words after it are not part of it.
        assertEquals("ABCD2345", valid("see this: phonediary://pair?code=ABCD2345 thanks").code)
    }

    @Test
    fun `a scheme-less URL with a code in its query reads`() {
        assertEquals("ABCD2345", valid("portal.example/join?code=ABCD2345").code)
    }

    @Test
    fun `text that is not a link is not a link`() {
        assertTrue(PairingUri.parse("ABCDEFGH") is PairingLink.PlainText)
        assertTrue(PairingUri.parse("please transfer the files") is PairingLink.PlainText)
        // A question mark that does not belong to a URL is not a query either.
        assertTrue(PairingUri.parse("what? ABCD2345") is PairingLink.PlainText)
    }

    @Test
    fun `a link with no code says so`() {
        val link = PairingUri.parse("phonediary://pair")

        assertTrue(link is PairingLink.MissingCode)
        assertEquals(PairingUri.HOST, (link as PairingLink.MissingCode).host)
    }

    @Test
    fun `a web link with no code is a missing code, not a wrong host`() {
        val link = PairingUri.parse("https://portal.example/r")

        assertTrue(link is PairingLink.MissingCode)
        assertEquals("https", (link as PairingLink.MissingCode).scheme)
    }

    @Test
    fun `a link that is not a web link and not phonediary is neither`() {
        val link = PairingUri.parse("intent://pair#Intent;scheme=phonediary;package=com.jeffers.phonediary")

        assertTrue(link is PairingLink.WrongSchemeHost)
        assertEquals("intent", (link as PairingLink.WrongSchemeHost).scheme)
    }

    @Test
    fun `a phonediary link on another host with no code names the host`() {
        val link = PairingUri.parse("phonediary://other?from=qr")

        assertTrue(link is PairingLink.WrongSchemeHost)
        assertEquals("other", (link as PairingLink.WrongSchemeHost).host)
    }

    @Test
    fun `a link with a damaged code reports the damaged value`() {
        assertEquals("ABCDO234", (PairingUri.parse("phonediary://pair?code=ABCDO234") as PairingLink.InvalidCode).code)
        assertEquals("ABCD234", (PairingUri.parse("phonediary://pair?code=ABCD234") as PairingLink.InvalidCode).code)
        // A value with nothing alphanumeric in it normalises to nothing at all; the
        // diagnosis still has a case for that (malformed), not a silent empty code.
        assertEquals("", (PairingUri.parse("phonediary://pair?code=----") as PairingLink.InvalidCode).code)
    }

    @Test
    fun `a blank code parameter is a missing code, not a damaged one`() {
        // The field shows "this link didn't carry a code" for an empty parameter, and the
        // parser must not turn it into a zero-length code that reads as malformed.
        assertTrue(PairingUri.parse("phonediary://pair?code=") is PairingLink.MissingCode)
        assertTrue(PairingUri.parse("phonediary://pair?code=   ") is PairingLink.MissingCode)
    }

    @Test
    fun `the strict policy only answers for the app's own link`() {
        assertEquals(
            "ABCD2345",
            (PairingUri.parse("phonediary://pair?code=ABCD2345", deepLink = true) as PairingLink.Valid).code,
        )
        assertTrue(PairingUri.parse("phonediary://other?code=ABCD2345", deepLink = true) is PairingLink.WrongSchemeHost)
        assertTrue(PairingUri.parse("https://portal.example/join?code=ABCD2345", deepLink = true) is PairingLink.WrongSchemeHost)
        assertTrue(PairingUri.parse("intent://pair", deepLink = true) is PairingLink.WrongSchemeHost)
    }

    @Test
    fun `the strict policy still reports a damaged code rather than the host`() {
        val link = PairingUri.parse("phonediary://pair?code=ABCDO234", deepLink = true)

        assertTrue(link is PairingLink.InvalidCode)
        assertEquals("ABCDO234", (link as PairingLink.InvalidCode).code)
    }

    @Test
    fun `the strict policy reports a missing code as missing`() {
        assertTrue(PairingUri.parse("phonediary://pair", deepLink = true) is PairingLink.MissingCode)
    }
}
