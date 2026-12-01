package com.jeffers.phonediary.admin

import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.ManagedDevicePolicy.EnforcementMode
import com.jeffers.phonediary.data.ManagedDevicePolicy.HardeningProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceOwnerPolicyTest {
    @Test
    fun `parses roadmap device owner controls without enabling unknown fields`() {
        val policy =
            ManagedDevicePolicy.fromBody(
                """
                {
                  "device_owner": {
                    "auto_update": true,
                    "hardening_profile": "strict",
                    "lock_debugging": false,
                    "lock_factory_reset": true,
                    "enforcement_mode": "suspend",
                    "system_apps": {"restore": true, "hidden": ["com.example.bloat"]},
                    "focus_lock_task": {"enabled": true, "packages": ["com.example.study"]},
                    "private_dns_host": "family.example.test",
                    "always_on_vpn": {"package": "com.example.vpn", "lockdown": true, "allowlist": []},
                    "frp_account_ids": ["parent@example.test"]
                  }
                }
                """.trimIndent(),
            )

        assertTrue(policy.autoUpdate)
        assertEquals(HardeningProfile.STRICT, policy.hardeningProfile)
        assertTrue(policy.lockFactoryReset)
        assertEquals(EnforcementMode.SUSPEND, policy.enforcementMode)
        assertEquals(setOf("com.example.bloat"), policy.hiddenSystemApps)
        assertTrue(policy.focusLockTask)
        assertEquals(setOf("com.example.study"), policy.focusPackages)
        assertEquals("family.example.test", policy.privateDnsHost)
        assertEquals("com.example.vpn", policy.vpnPackage)
        assertTrue(policy.vpnLockdown)
        assertEquals(listOf("parent@example.test"), policy.frpAccountIds)
    }

    @Test
    fun `defaults are transparent and do not hide or lock task`() {
        val policy = ManagedDevicePolicy.fromBody("{\"rules\":{\"apps\":[]}}")

        assertTrue(policy.autoUpdate)
        assertEquals(HardeningProfile.STANDARD, policy.hardeningProfile)
        assertEquals(EnforcementMode.OVERLAY, policy.enforcementMode)
        assertFalse(policy.focusLockTask)
        assertTrue(policy.hiddenSystemApps.isEmpty())
        assertTrue(policy.privateDnsHost == null)
        assertTrue(policy.frpAccountIds.isEmpty())
    }

    @Test
    fun `hardening tiers are symmetric and phase one updater is required for sideload lock`() {
        val dev = DeviceOwnerDecision.restrictions(HardeningProfile.DEV, false, false, updaterReady = true)
        val standard = DeviceOwnerDecision.restrictions(HardeningProfile.STANDARD, false, false, updaterReady = true)
        val strict = DeviceOwnerDecision.restrictions(HardeningProfile.STRICT, false, false, updaterReady = true)
        val strictOptOut = DeviceOwnerDecision.restrictions(HardeningProfile.STRICT, false, false, updaterReady = false)

        assertTrue(dev.contains(DeviceOwnerRestrictions.CONFIG_DATE_TIME))
        assertFalse(dev.contains(DeviceOwnerRestrictions.ADD_USER))
        assertTrue(standard.contains(DeviceOwnerRestrictions.SAFE_BOOT))
        assertTrue(standard.contains(DeviceOwnerRestrictions.ADD_USER))
        assertTrue(standard.contains(DeviceOwnerRestrictions.INSTALL_UNKNOWN_SOURCES_GLOBALLY))
        assertTrue(strict.contains(DeviceOwnerRestrictions.DEBUGGING_FEATURES))
        assertTrue(strict.contains(DeviceOwnerRestrictions.FACTORY_RESET))
        assertFalse(strictOptOut.contains(DeviceOwnerRestrictions.INSTALL_UNKNOWN_SOURCES_GLOBALLY))
    }
}
