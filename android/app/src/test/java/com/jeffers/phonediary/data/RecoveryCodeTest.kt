package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryCodeTest {
    @Test
    fun `a pasted sentence or link is never treated as a legacy recovery code`() {
        // Its letters and digits strip down to eighteen hex-ish characters, which used to
        // flip the setup screen into recovery when someone pasted a chat message.
        assertNull(RecoveryCode.toSendable("Hi, use this code: ABCD2345 (sent 12/18)"))
        assertNull(RecoveryCode.toSendable("https://portal.example/pair?code=ABCDEF0123456789AB"))
        assertFalse(RecoveryCode.isLegacyOnly("Hi, use this code: ABCD2345 (sent 12/18)"))
        // A bare code with separators is still a code.
        assertEquals("ABCDEF0123456789AB", RecoveryCode.toSendable("ABCDEF01 2345 6789 AB"))
    }

    @Test
    fun `a bare number or date is not a legacy recovery token`() {
        // Legacy hex tokens are random and carry letters; 20 digits would otherwise pass
        // as one and flip the setup screen into recovery.
        assertNull(RecoveryCode.toSendable("12345678901234567890"))
        assertNull(RecoveryCode.toSendable("2026-12-18 1234567890"))
        assertFalse(RecoveryCode.isLegacyOnly("12345678901234567890"))
    }

    @Test
    fun `normalizes the parent-readable recovery code`() {
        assertEquals("ABCDEF0123456789ABCD", RecoveryCode.toSendable("abcd-ef01 2345-6789 abcd"))
    }

    @Test
    fun `accepts a legacy hosted recovery token`() {
        assertEquals("F0254829004B49385A", RecoveryCode.toSendable("f025-4829 004b 4938 5a"))
    }

    @Test
    fun `accepts the current pairing-alphabet recovery code`() {
        assertEquals("MAUX9EJD", RecoveryCode.toSendable("maux-9ejd"))
    }

    @Test
    fun `only a legacy hex token is recovery-only`() {
        assertTrue(RecoveryCode.isLegacyOnly("F0254829004B49385A"))
        assertTrue(RecoveryCode.isLegacyOnly("ABCDEF0123456789ABCD"))
        // The current form could be either kind of code, so it is never recovery-only.
        assertFalse(RecoveryCode.isLegacyOnly("MAUX9EJD"))
    }

    @Test
    fun `rejects a pairing code or malformed recovery token`() {
        assertNull(RecoveryCode.toSendable("ABCD"))
        assertNull(RecoveryCode.toSendable("ABCDEF0123456789ABC"))
        assertNull(RecoveryCode.toSendable("ABCDEF0123456789ABCG"))
        // Eight symbols, but one is outside the shared alphabet.
        assertNull(RecoveryCode.toSendable("MAUX9EJI"))
    }
}
