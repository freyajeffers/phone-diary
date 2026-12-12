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
    fun `emergency package resolution includes dial and emergency call actions`() {
        assertEquals(
            setOf(android.content.Intent.ACTION_DIAL, "android.intent.action.CALL_EMERGENCY"),
            DeviceOwnerPolicyController.emergencyIntentActions(),
        )
    }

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
                    "lock_tethering": true,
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
        assertTrue(policy.lockTethering)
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
    fun `quarantine is on unless the policy turns it off, and lists approvals as packages`() {
        // Absent block: a managed phone from an older policy still holds new apps.
        val defaults = ManagedDevicePolicy.fromBody("""{"device_owner":{}}""")
        assertTrue(defaults.quarantine.enabled)
        assertEquals(emptySet<String>(), defaults.quarantine.approved)

        val off =
            ManagedDevicePolicy.fromBody(
                """{"device_owner":{"quarantine":{"enabled":false}}}""",
            )
        assertFalse(off.quarantine.enabled)

        val listed =
            ManagedDevicePolicy.fromBody(
                """
                {"rules":{"device_owner":{"quarantine":{
                  "approved":["com.example.reader","not a package",42]
                }}}}
                """.trimIndent(),
            )
        assertTrue(listed.quarantine.enabled)
        assertEquals(setOf("com.example.reader"), listed.quarantine.approved)

        // A malformed switch is not read as "off": a typo must not quietly stop the guard.
        val typo =
            ManagedDevicePolicy.fromBody(
                """{"device_owner":{"quarantine":{"enabled":"yes-please"}}}""",
            )
        assertTrue(typo.quarantine.enabled)
    }

    @Test
    fun `the bedtime camera switch is read as one boolean and defaults to off`() {
        val defaults = ManagedDevicePolicy.fromBody("""{"device_owner":{}}""")
        assertFalse(defaults.cameraDuringBedtime)

        val on =
            ManagedDevicePolicy.fromBody(
                """{"device_owner":{"camera":{"disabled_during_bedtime":true}}}""",
            )
        assertTrue(on.cameraDuringBedtime)

        // The nested location is accepted like every other block in this document.
        val nested =
            ManagedDevicePolicy.fromBody(
                """{"rules":{"device_owner":{"camera":{"disabled_during_bedtime":true}}}}""",
            )
        assertTrue(nested.cameraDuringBedtime)

        // A typo reads as off, not as a restriction nobody asked for.
        val typo =
            ManagedDevicePolicy.fromBody(
                """{"device_owner":{"camera":{"disabled_during_bedtime":"yes-please"}}}""",
            )
        assertFalse(typo.cameraDuringBedtime)
    }

    @Test
    fun `accepts roadmap aliases for updater, system apps, focus, VPN, and hybrid enforcement`() {
        val policy =
            ManagedDevicePolicy.fromBody(
                """
                {
                  "device_owner": {
                    "auto_update": {"enabled": false, "repo_url": "https://fdroid.freyajeffers.rocks/repo/", "curated_pkgs": ["com.jeffers.pantrycraft"]},
                    "enforcement_mode": "hybrid",
                    "system_apps": {"allow": ["com.android.camera"], "hide": ["com.example.bloat"]},
                    "focus_lock_task": {"enabled": true, "allow_packages": ["com.example.study"]},
                    "always_on_vpn": {"package": "com.example.vpn", "lockdown": true, "exempt": ["com.example.sync"]}
                  }
                }
                """.trimIndent(),
            )

        assertFalse(policy.autoUpdate)
        assertEquals("https://fdroid.freyajeffers.rocks/repo/", policy.updateRepositoryUrl)
        assertEquals(setOf("com.jeffers.pantrycraft"), policy.curatedUpdatePackages)
        assertEquals(EnforcementMode.HYBRID, policy.enforcementMode)
        assertEquals(setOf("com.android.camera"), policy.allowedSystemApps)
        assertEquals(setOf("com.example.bloat"), policy.hiddenSystemApps)
        assertEquals(setOf("com.example.study"), policy.focusPackages)
        assertEquals(setOf("com.example.sync"), policy.vpnAllowlist)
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
        assertEquals(null, policy.bedtime)
        assertEquals(null, policy.focusSchedule)
    }

    @Test
    fun `parses bedtime and focus schedules without enabling either by default`() {
        val policy =
            ManagedDevicePolicy.fromBody(
                """
                {
                  "device_owner": {
                    "bedtime": {"start": "22:00", "end": "07:00"},
                    "focus_lock_task": {
                      "enabled": true,
                      "packages": ["com.example.study"],
                      "schedule": {"start": "08:30", "end": "10:15"}
                    }
                  }
                }
                """.trimIndent(),
            )

        assertEquals(java.time.LocalTime.of(22, 0), policy.bedtime?.start)
        assertEquals(java.time.LocalTime.of(7, 0), policy.bedtime?.end)
        assertEquals(java.time.LocalTime.of(8, 30), policy.focusSchedule?.start)
        assertEquals(java.time.LocalTime.of(10, 15), policy.focusSchedule?.end)
    }

    @Test
    fun `invalid schedules are ignored rather than becoming an unsafe all-day lock`() {
        val policy =
            ManagedDevicePolicy.fromBody(
                """
                {"device_owner":{"bedtime":{"start":"not-time","end":"07:00"},"focus_lock_task":{"schedule":{"start":"08:00"}}}}
                """.trimIndent(),
            )

        assertEquals(null, policy.bedtime)
        assertEquals(null, policy.focusSchedule)
    }

    @Test
    fun `hardening tiers are symmetric and sideload lock depends on updater readiness`() {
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
        assertTrue(
            DeviceOwnerDecision
                .restrictions(
                    profile = HardeningProfile.DEV,
                    lockDebugging = false,
                    lockFactoryReset = false,
                    updaterReady = false,
                    tetheringLocked = true,
                ).contains(DeviceOwnerRestrictions.CONFIG_TETHERING),
        )
    }

    @Test
    fun `required mutation aggregation fails closed on any failed control`() {
        assertTrue(DeviceOwnerPolicyController.allRequiredMutationsApplied(listOf(true, true, true)))
        assertFalse(DeviceOwnerPolicyController.allRequiredMutationsApplied(listOf(true, false, true)))
    }
}
