package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a `phonediary://pair` intent carries (T28).
 *
 * The parser and the UI are tested separately: `PairingUriTest` pins how a link is read,
 * and this pins the decision an intent gets from it — a code to fill in, or the sentence
 * that says why there isn't one. The interesting cases are the ones that must NOT fill
 * the field: a link from another app, a link with no code, and a link whose code is damaged.
 */
class PairLinkIntentTest {
    @Test
    fun `an intent without a link is not a link`() {
        assertNull(parsePairLinkIntent(null))
        assertNull(parsePairLinkIntent("   "))
    }

    @Test
    fun `this app's own link prefills the code it carries`() {
        assertEquals("ABCD2345", parsePairLinkIntent("phonediary://pair?code=ABCD2345")!!.code)
    }

    @Test
    fun `the code is read in any case and with its separators`() {
        assertEquals("ABCD2345", parsePairLinkIntent("phonediary://pair?code=abcd-2345")!!.code)
    }

    @Test
    fun `a link may carry other parameters and still prefill`() {
        val request = parsePairLinkIntent("phonediary://pair?from=portal&code=ABCD2345")!!
        assertEquals("ABCD2345", request.code)
        assertNull(request.message)
    }

    @Test
    fun `a link with a short code shows why it is incomplete`() {
        val request = parsePairLinkIntent("phonediary://pair?code=ABCD23")!!
        assertNull(request.code)
        assertNotNull(request.message)
        assertTrue(
            "the sentence should say the code is not complete yet, was: ${request.message}",
            request.message!!.contains("not complete yet", ignoreCase = true),
        )
    }

    @Test
    fun `a link with a character the alphabet cannot hold names it`() {
        val request = parsePairLinkIntent("phonediary://pair?code=ABCDO234")!!
        assertNull(request.code)
        assertNotNull(request.message)
        assertTrue(
            "the sentence should name the character, was: ${request.message}",
            request.message!!.contains("O"),
        )
    }

    @Test
    fun `a link that is not this app's own is refused even with a good code`() {
        // Strict mode: the app only answers its own link. A forwarded portal URL is
        // still readable when it is pasted into the field, but an intent from another
        // app must not be able to fill this one's pairing field.
        val request = parsePairLinkIntent("https://portal.example/join?code=ABCD2345")!!
        assertNull(request.code)
        assertNotNull(request.message)
    }

    @Test
    fun `a link with no code says so rather than looking like a typo`() {
        val request = parsePairLinkIntent("phonediary://pair")!!
        assertNull(request.code)
        assertNotNull(request.message)
        assertTrue(
            "the sentence should say the link carried no code, was: ${request.message}",
            request.message!!.contains("didn't carry a pairing code", ignoreCase = true),
        )
    }

    @Test
    fun `text with no scheme is still read for a code`() {
        // The field and the scanner already read a paste this way; an intent that carries
        // a bare code should not become a refusal.
        assertEquals("ABCD2345", parsePairLinkIntent("ABCD2345")!!.code)
    }

    @Test
    fun `a query without the app's scheme is not this app's link`() {
        // Strict mode: the scheme and host decide whose link it is, not whether a code is
        // inside it.
        val request = parsePairLinkIntent("?code=ABCD2345")!!
        assertNull(request.code)
        assertNotNull(request.message)
    }

    @Test
    fun `text that holds no code is refused with the ordinary diagnosis`() {
        val request = parsePairLinkIntent("hello there")!!
        assertNull(request.code)
        assertNotNull(request.message)
    }
}
