package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import org.junit.Assert.assertEquals
import org.junit.Test

class ProvisioningModeTest {
    @Test
    fun `fully managed mode is preferred when both modes are allowed`() {
        assertEquals(
            DevicePolicyManager.PROVISIONING_MODE_FULLY_MANAGED_DEVICE,
            selectProvisioningMode(
                listOf(
                    DevicePolicyManager.PROVISIONING_MODE_MANAGED_PROFILE,
                    DevicePolicyManager.PROVISIONING_MODE_FULLY_MANAGED_DEVICE,
                ),
            ),
        )
    }

    @Test
    fun `managed profile is selected when full management is unavailable`() {
        assertEquals(
            DevicePolicyManager.PROVISIONING_MODE_MANAGED_PROFILE,
            selectProvisioningMode(listOf(DevicePolicyManager.PROVISIONING_MODE_MANAGED_PROFILE)),
        )
    }

    @Test
    fun `fully managed mode is the fallback when no mode is supplied`() {
        assertEquals(
            DevicePolicyManager.PROVISIONING_MODE_FULLY_MANAGED_DEVICE,
            selectProvisioningMode(emptyList()),
        )
    }
}
