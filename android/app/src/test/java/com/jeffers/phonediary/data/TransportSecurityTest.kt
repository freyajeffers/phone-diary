package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R10-NET-01: what this app will and will not send a request to, and what it will accept back.
 *
 * Each of these has failed somewhere before: a release build pointed at `http://`, a captive
 * portal answering `200` with a login page, and a server that never finished its body.
 */
class TransportSecurityTest {
    @Test
    fun `https is always acceptable`() {
        assertNull(TransportSecurity.refuseReason("https://abc.supabase.co", allowCleartext = false))
    }

    @Test
    fun `a release build refuses a plaintext backend`() {
        assertEquals(
            "refusing a plaintext backend in this build",
            TransportSecurity.refuseReason("http://abc.supabase.co", allowCleartext = false),
        )
    }

    @Test
    fun `a debug build may talk to its own stack and nothing else in the clear`() {
        assertNull(TransportSecurity.refuseReason("http://10.0.2.2:54321", allowCleartext = true))
        assertNull(TransportSecurity.refuseReason("http://192.168.240.1:54321", allowCleartext = true))
        assertNull(TransportSecurity.refuseReason("http://localhost:54321", allowCleartext = true))
        // A debug build that talked plain HTTP to the internet would hide the bug this exists
        // to catch.
        assertTrue(TransportSecurity.refuseReason("http://evil.example.com", allowCleartext = true) != null)
    }

    @Test
    fun `a blank or unsupported backend is refused with a reason`() {
        assertTrue(TransportSecurity.refuseReason("", allowCleartext = true) != null)
        assertTrue(TransportSecurity.refuseReason("ftp://abc.supabase.co", allowCleartext = true) != null)
    }

    @Test
    fun `hosts are read from the authority and not from a path`() {
        assertEquals("abc.supabase.co", TransportSecurity.hostOf("https://abc.supabase.co/auth/v1/token"))
        assertEquals("10.0.2.2", TransportSecurity.hostOf("http://10.0.2.2:54321/rest/v1"))
        assertEquals("::1", TransportSecurity.hostOf("http://[::1]:54321/"))
        assertNull(TransportSecurity.hostOf("not a url"))
    }

    @Test
    fun `two mebibytes is the cap, declared or streamed`() {
        assertTrue(TransportSecurity.lengthAcceptable(0))
        assertTrue(TransportSecurity.lengthAcceptable(TransportSecurity.MAX_RESPONSE_BYTES.toLong()))
        assertFalse(TransportSecurity.lengthAcceptable(TransportSecurity.MAX_RESPONSE_BYTES.toLong() + 1))
        assertFalse(TransportSecurity.lengthAcceptable(-1))
        // Exactly two mebibytes is the cap, so a body that reaches it is still read and the
        // first byte past it is the refusal.
        assertFalse(TransportSecurity.exceedsCap(TransportSecurity.MAX_RESPONSE_BYTES))
        assertTrue(TransportSecurity.exceedsCap(TransportSecurity.MAX_RESPONSE_BYTES + 1))
    }

    @Test
    fun `an html page is not an answer`() {
        // The captive-portal case: 200 OK, text/html, a login form.
        assertFalse(TransportSecurity.looksLikeJson("text/html", "<html><body>Sign in</body></html>"))
        assertFalse(TransportSecurity.looksLikeJson(null, "<html></html>"))
        assertTrue(TransportSecurity.looksLikeJson("application/json", """{"ok":true}"""))
        assertTrue(TransportSecurity.looksLikeJson("application/json; charset=utf-8", """[{"id":1}]"""))
        assertTrue(TransportSecurity.looksLikeJson(null, "null"))
    }

    @Test
    fun `an empty body is not a failure`() {
        // 204 and an empty 200 are legitimate answers.
        assertTrue(TransportSecurity.looksLikeJson("application/json", ""))
        assertTrue(TransportSecurity.looksLikeJson(null, "   "))
    }

    @Test
    fun `the collection gate is closed until a local yes exists`() {
        try {
            CollectionGate.install(resolver = { false })
            assertFalse(CollectionGate.allows("screen_text"))
            assertFalse(CollectionGate.allows("location_precise"))
            // Categories that are not Class D are not gated: coarse location and usage are
            // decided by Android's own permission, not by this switch.
            assertTrue(CollectionGate.allows("location"))
            assertTrue(CollectionGate.allows("usage"))

            CollectionGate.install(resolver = { it == "screen_text" })
            assertTrue(CollectionGate.allows("screen_text"))
            assertFalse(
                "notification words are someone else's words: a yes for screen text is not a yes here",
                CollectionGate.allows("notification_text"),
            )

            // The policy asking is what produces a list of escalations, not a permission.
            assertEquals(
                setOf("screen_text", "camera", "sms_text"),
                CollectionGate.escalations(listOf("screen_text", "camera", "notifications", "sms_text", "usage")),
            )
        } finally {
            // The gate is process-wide state; leaving it open would leak into any later test.
            CollectionGate.install(resolver = { false })
        }
    }
}
