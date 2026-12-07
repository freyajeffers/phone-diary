package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The block list is the promise "this app is not recorded". Its parsing is pure,
 * so it is tested here; the capture paths that consult it are exercised on a device.
 */
class CaptureBlocklistTest {
    @Test
    fun `an empty list blocks nothing`() {
        assertTrue(CaptureBlocklist.parseBlocked("").isEmpty())
        assertTrue(CaptureBlocklist.parseBlocked("   ").isEmpty())
    }

    @Test
    fun `packages are split and trimmed`() {
        assertEquals(
            setOf("com.example.one", "com.example.two"),
            CaptureBlocklist.parseBlocked("com.example.one, com.example.two"),
        )
    }

    @Test
    fun `duplicates and trailing separators do not create blank entries`() {
        assertEquals(
            setOf("com.example.one"),
            CaptureBlocklist.parseBlocked("com.example.one,,com.example.one,"),
        )
        assertFalse("" in CaptureBlocklist.parseBlocked("com.example.one,"))
    }
}
