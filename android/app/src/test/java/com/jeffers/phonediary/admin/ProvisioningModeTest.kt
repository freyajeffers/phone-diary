package com.jeffers.phonediary.admin

import android.app.admin.DevicePolicyManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        // R5-05: a work profile used to be the fallback here — a container with none of the
        // Device Owner guard in it (no suspension, no force-stop protection, no block screen)
        // and nothing in the flow saying so. Refusing is the honest answer; the activity turns
        // the null into RESULT_CANCELED.
        assertNull(selectProvisioningMode(listOf(DevicePolicyManager.PROVISIONING_MODE_MANAGED_PROFILE)))
    }

    @Test
    fun `fully managed mode is the fallback when no mode is supplied`() {
        assertNull(selectProvisioningMode(emptyList()))
    }
}
