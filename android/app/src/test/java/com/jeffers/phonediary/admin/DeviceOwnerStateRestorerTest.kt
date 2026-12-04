package com.jeffers.phonediary.admin

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceOwnerStateRestorerTest {
    @Test
    fun `suspension restoration requires an exact effective state match`() {
        assertTrue(DeviceOwnerStateRestorer.suspensionStateMatches(expected = false, actual = false))
        assertTrue(DeviceOwnerStateRestorer.suspensionStateMatches(expected = true, actual = true))
        assertFalse(DeviceOwnerStateRestorer.suspensionStateMatches(expected = false, actual = true))
        assertFalse(DeviceOwnerStateRestorer.suspensionStateMatches(expected = true, actual = false))
    }
}
