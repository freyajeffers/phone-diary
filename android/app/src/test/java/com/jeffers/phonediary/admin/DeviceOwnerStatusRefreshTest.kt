package com.jeffers.phonediary.admin

import androidx.lifecycle.Lifecycle
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceOwnerStatusRefreshTest {
    @Test
    fun `status refreshes when the screen resumes`() {
        assertTrue(DeviceOwnerStatusRefresh.shouldRefresh(Lifecycle.Event.ON_RESUME))
        assertFalse(DeviceOwnerStatusRefresh.shouldRefresh(Lifecycle.Event.ON_PAUSE))
    }
}
