package com.jeffers.phonediary

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The nickname a phone gives itself at enrollment. "Android phone" is the fallback, not
 * the default: hardcoding it meant a family with two children saw two identical phones
 * in the portal and could not tell which was which.
 */
class DeviceNameTest {

    @Test
    fun `the model is used when it is known`() {
        assertEquals("Pixel 7a", defaultDeviceName("Pixel 7a"))
        assertEquals("SM-F741U", defaultDeviceName("SM-F741U"))
    }

    @Test
    fun `whitespace is not a name`() {
        assertEquals("Android phone", defaultDeviceName("   "))
        assertEquals("Android phone", defaultDeviceName(""))
        assertEquals("Android phone", defaultDeviceName(null))
    }

    @Test
    fun `the literal unknown is not a name`() {
        assertEquals("Android phone", defaultDeviceName("unknown"))
        assertEquals("Android phone", defaultDeviceName("Unknown"))
    }
}
