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
    fun `enabled baseline missing from inventory is reported explicitly`() {
        assertEquals(
            setOf("com.android.camera"),
            SystemAppPolicy.missingBaselinePackages(
                baselines =
                    listOf(
                        DeviceOwnerSystemAppBaseline("com.android.camera", enabled = true),
                        DeviceOwnerSystemAppBaseline("com.android.clock", enabled = false),
                    ),
                currentEnabled = mapOf("com.android.clock" to false),
                excludedPackages = emptySet(),
            ),
        )
    }

    @Test
    fun `system app restore includes stripped system packages not installed for this user`() {
        assertEquals(
            setOf("com.android.camera", "com.android.settings"),
            SystemAppPolicy
                .restoreTargets(
                    baselines =
                        listOf(
                            DeviceOwnerSystemAppBaseline("com.android.camera", enabled = true),
                            DeviceOwnerSystemAppBaseline("com.android.clock", enabled = false),
                            DeviceOwnerSystemAppBaseline("com.jeffers.phonediary", enabled = true),
                        ),
                    currentEnabled = mapOf("com.android.camera" to false, "com.android.settings" to false),
                    excludedPackages = setOf("com.jeffers.phonediary"),
                    strippedSystemApps = setOf("com.android.settings"),
                ).toSet(),
        )
    }
}
