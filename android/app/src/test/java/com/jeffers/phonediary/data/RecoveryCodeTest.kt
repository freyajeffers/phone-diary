package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecoveryCodeTest {
    @Test
    fun `normalizes the parent-readable recovery code`() {
        assertEquals("ABCDEF0123456789ABCD", RecoveryCode.toSendable("abcd-ef01 2345-6789 abcd"))
    }

    @Test
    fun `accepts a legacy hosted recovery token`() {
        assertEquals("F0254829004B49385A", RecoveryCode.toSendable("f025-4829 004b 4938 5a"))
    }

    @Test
    fun `rejects a pairing code or malformed recovery token`() {
        assertNull(RecoveryCode.toSendable("ABCD2345"))
        assertNull(RecoveryCode.toSendable("ABCDEF0123456789ABC"))
        assertNull(RecoveryCode.toSendable("ABCDEF0123456789ABCG"))
    }
}
