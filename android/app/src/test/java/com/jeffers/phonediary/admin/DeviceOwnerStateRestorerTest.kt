package com.jeffers.phonediary.admin

import org.junit.Assert.assertEquals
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

    @Test
    fun `offboarding skips a package the phone no longer has and only that`() {
        assertEquals(BaselineRestore.SKIP, baselineRestoreAction(PackageInstallState.NOT_INSTALLED))
        assertEquals(BaselineRestore.RESTORE, baselineRestoreAction(PackageInstallState.INSTALLED))
        // A platform that will not say whether it has the package is not the same as one
        // that says it does not: the second can be skipped, the first must keep the owner
        // in place.
        assertEquals(BaselineRestore.FAIL, baselineRestoreAction(PackageInstallState.UNREADABLE))
    }
}
