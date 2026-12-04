package com.jeffers.phonediary.admin

import org.junit.Assert.assertEquals
import org.junit.Test

class SystemAppPolicyTest {
    @Test
    fun `configured system app targets exclude the controller and blank values`() {
        assertEquals(
            setOf("com.android.camera", "com.android.contacts"),
            SystemAppPolicy.enableTargets(
                configured = setOf("com.android.camera", "", "com.jeffers.phonediary", "com.android.contacts"),
                applicationId = "com.jeffers.phonediary",
            ),
        )
    }

    @Test
    fun `baseline utility restore includes a clock provider`() {
        assertEquals(
            setOf("dial", "messaging", "camera", "clock", "contacts"),
            SystemAppPolicy.baselineUtilityKinds(),
        )
    }

    @Test
    fun `system app restore targets every disabled system baseline and skips controller`() {
        assertEquals(
            setOf("com.android.camera"),
            SystemAppPolicy
                .restoreTargets(
                    baselines =
                        listOf(
                            DeviceOwnerSystemAppBaseline("com.android.camera", enabled = true),
                            DeviceOwnerSystemAppBaseline("com.android.clock", enabled = false),
                            DeviceOwnerSystemAppBaseline("com.jeffers.phonediary", enabled = true),
                        ),
                    currentEnabled = mapOf("com.android.camera" to false, "com.android.clock" to false),
                    excludedPackages = setOf("com.jeffers.phonediary"),
                ).toSet(),
        )
    }
}
