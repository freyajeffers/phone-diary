package com.jeffers.phonediary.limits

import com.jeffers.phonediary.admin.DeviceOwnerGuard
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Re-arming the accessibility switch is the one thing a Device Owner buys, and it must never
 * happen on an ordinary install: the write is refused by Android unless the app owns the
 * phone, and a crash there would take the watchdog down with it.
 */
class DeviceOwnerGuardTest {
    @Test
    fun `an owner with the switch off re-arms`() {
        assertTrue(DeviceOwnerGuard.shouldRearm(isOwner = true, guardOn = false))
    }

    @Test
    fun `an owner whose switch is already on does nothing`() {
        assertFalse(DeviceOwnerGuard.shouldRearm(isOwner = true, guardOn = true))
    }

    @Test
    fun `a normal install never tries`() {
        assertFalse(DeviceOwnerGuard.shouldRearm(isOwner = false, guardOn = false))
        assertFalse(DeviceOwnerGuard.shouldRearm(isOwner = false, guardOn = true))
    }
}
