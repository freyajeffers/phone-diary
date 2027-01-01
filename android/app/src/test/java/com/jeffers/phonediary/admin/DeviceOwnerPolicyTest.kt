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
    fun `a policy that says nothing about enforcement leaves the stronger mode on`() {
        // R10-ADV1-02: a Device Owner phone defaults to suspension. An older or hand-written
        // policy body with no `enforcement_mode` used to parse back as OVERLAY — the mode the
        // audit named as the bypass — so the phone silently switched to the weaker half every
        // time the store was re-read. A phone that is not the owner still gets an overlay,
        // because `DeviceOwnerRuntimePolicy` answers that for `isOwner = false` regardless.
        val silent = ManagedDevicePolicy.fromBody("""{"device_owner":{"auto_update":false}}""")
        assertEquals(EnforcementMode.SUSPEND, silent.enforcementMode)

        val unreadable = ManagedDevicePolicy.fromBody("""{"device_owner":{"enforcement_mode":"sometimes"}}""")
        assertEquals(EnforcementMode.SUSPEND, unreadable.enforcementMode)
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
        // Suspension, not the overlay the audit named as a bypass (R10-ADV1-02). A phone that
        // is not the Device Owner still falls back to an overlay at runtime.
        assertEquals(EnforcementMode.SUSPEND, policy.enforcementMode)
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
    fun `parses rules bedtime and focus weekday-weekend schedules without device_owner`() {
        val policy =
            ManagedDevicePolicy.fromBody(
                """
                {
                  "rules": {
                    "apps": [],
                    "bedtime": {
                      "weekdays": {"start": "21:00", "end": "07:00"},
                      "weekends": {"start": "22:30", "end": "08:30"}
                    },
                    "focus": {
                      "enabled": true,
                      "packages": ["org.kiwix.kiwixmobile"],
                      "schedule": {
                        "weekdays": {"start": "08:00", "end": "15:00"}
                      }
                    }
                  }
                }
                """.trimIndent(),
            )

        assertTrue(policy.hasBedtimeSchedule())
        assertTrue(policy.hasFocusSchedule())
        assertTrue(policy.focusLockTask)
        assertEquals(setOf("org.kiwix.kiwixmobile"), policy.focusPackages)
        assertEquals(
            ManagedDevicePolicy.DailyWindow(java.time.LocalTime.of(21, 0), java.time.LocalTime.of(7, 0)),
            policy.bedtimeFor(java.time.DayOfWeek.WEDNESDAY),
        )
        assertEquals(
            ManagedDevicePolicy.DailyWindow(java.time.LocalTime.of(22, 30), java.time.LocalTime.of(8, 30)),
            policy.bedtimeFor(java.time.DayOfWeek.SATURDAY),
        )
        assertEquals(
            ManagedDevicePolicy.DailyWindow(java.time.LocalTime.of(8, 0), java.time.LocalTime.of(15, 0)),
            policy.focusScheduleFor(java.time.DayOfWeek.MONDAY),
        )
        assertEquals(null, policy.focusScheduleFor(java.time.DayOfWeek.SUNDAY))
    }

    @Test
    fun `rules bedtime and focus take precedence over device_owner schedules`() {
        val policy =
            ManagedDevicePolicy.fromBody(
                """
                {
                  "rules": {
                    "bedtime": {"start": "20:30", "end": "06:30"},
                    "focus": {
                      "enabled": true,
                      "packages": ["com.example.reader"],
                      "schedule": {"start": "09:00", "end": "14:00"}
                    }
                  },
                  "device_owner": {
                    "bedtime": {"start": "22:00", "end": "07:00"},
                    "focus_lock_task": {
                      "enabled": false,
                      "packages": ["com.example.old"],
                      "schedule": {"start": "08:00", "end": "15:00"}
                    }
                  }
                }
                """.trimIndent(),
            )

        assertEquals(java.time.LocalTime.of(20, 30), policy.bedtimeFor(java.time.DayOfWeek.TUESDAY)?.start)
        assertTrue(policy.focusLockTask)
        assertEquals(setOf("com.example.reader"), policy.focusPackages)
        assertEquals(java.time.LocalTime.of(9, 0), policy.focusScheduleFor(java.time.DayOfWeek.TUESDAY)?.start)
    }

    @Test
    fun `hardening tiers are symmetric and sideload locks apply to every managed profile`() {
        val dev = DeviceOwnerDecision.restrictions(HardeningProfile.DEV, false, false)
        val standard = DeviceOwnerDecision.restrictions(HardeningProfile.STANDARD, false, false)
        val strict = DeviceOwnerDecision.restrictions(HardeningProfile.STRICT, false, false)

        assertTrue(dev.contains(DeviceOwnerRestrictions.CONFIG_DATE_TIME))
        assertFalse(dev.contains(DeviceOwnerRestrictions.ADD_USER))
        assertTrue(standard.contains(DeviceOwnerRestrictions.SAFE_BOOT))
        assertTrue(standard.contains(DeviceOwnerRestrictions.ADD_USER))
        assertTrue(standard.contains(DeviceOwnerRestrictions.INSTALL_UNKNOWN_SOURCES_GLOBALLY))
        assertTrue(strict.contains(DeviceOwnerRestrictions.DEBUGGING_FEATURES))
        assertTrue(strict.contains(DeviceOwnerRestrictions.FACTORY_RESET))
        assertTrue(
            DeviceOwnerDecision
                .restrictions(
                    profile = HardeningProfile.DEV,
                    lockDebugging = false,
                    lockFactoryReset = false,
                    tetheringLocked = true,
                ).contains(DeviceOwnerRestrictions.CONFIG_TETHERING),
        )
    }

    @Test
    fun `a managed profile locks wireless ADB and sideloading whatever else it allows`() {
        // R10-ADV1-04. These used to hang off `lockDebugging` and `autoUpdate`, so a family that
        // turned automatic updates off silently re-opened wireless ADB and sideloading.
        listOf(HardeningProfile.STANDARD, HardeningProfile.STRICT).forEach { profile ->
            val restrictions = DeviceOwnerDecision.restrictions(profile, lockDebugging = false, lockFactoryReset = false)
            assertTrue(restrictions.contains(DeviceOwnerRestrictions.DEBUGGING_FEATURES))
            assertTrue(restrictions.contains(DeviceOwnerRestrictions.INSTALL_UNKNOWN_SOURCES_GLOBALLY))
            assertTrue(restrictions.contains(DeviceOwnerRestrictions.CONFIG_CREDENTIALS))
        }
        // And a DEV build is not a managed phone: nothing is taken away.
        val dev = DeviceOwnerDecision.restrictions(HardeningProfile.DEV, lockDebugging = false, lockFactoryReset = false)
        assertFalse(dev.contains(DeviceOwnerRestrictions.DEBUGGING_FEATURES))
        assertFalse(dev.contains(DeviceOwnerRestrictions.INSTALL_UNKNOWN_SOURCES_GLOBALLY))
    }

    @Test
    fun `secondary profiles are refused at every level and only where the platform knows them`() {
        // R10-ADV1-01. User switching and managed profiles are always refused; the clone and
        // Private Space names are added only on the API level that enforces them, because a
        // restriction a device does not know cannot be read back and would fail the whole policy.
        val android13 = DeviceOwnerDecision.restrictions(HardeningProfile.STANDARD, false, false, sdkInt = 33)
        assertTrue(android13.contains(DeviceOwnerRestrictions.USER_SWITCH))
        assertTrue(android13.contains(DeviceOwnerRestrictions.ADD_MANAGED_PROFILE))
        assertFalse(android13.contains(DeviceOwnerRestrictions.ADD_CLONE_PROFILE))
        assertFalse(android13.contains(DeviceOwnerRestrictions.ADD_PRIVATE_PROFILE))

        val android14 = DeviceOwnerDecision.restrictions(HardeningProfile.STANDARD, false, false, sdkInt = 34)
        assertTrue(android14.contains(DeviceOwnerRestrictions.ADD_CLONE_PROFILE))
        assertFalse(android14.contains(DeviceOwnerRestrictions.ADD_PRIVATE_PROFILE))

        val android15 = DeviceOwnerDecision.restrictions(HardeningProfile.STANDARD, false, false, sdkInt = 35)
        assertTrue(android15.contains(DeviceOwnerRestrictions.ADD_CLONE_PROFILE))
        assertTrue(android15.contains(DeviceOwnerRestrictions.ADD_PRIVATE_PROFILE))
    }

    @Test
    fun `the managed restriction inventory covers everything a profile can ask for`() {
        // `managedRestrictions` is what offboarding clears and restores. A name missing from it
        // is a name a phone keeps for ever after a parent stops managing it.
        assertTrue(DeviceOwnerDecision.allRestrictions().containsAll(DeviceOwnerDecision.secondaryProfileRestrictions(35)))
        listOf(HardeningProfile.STANDARD, HardeningProfile.STRICT).forEach { profile ->
            val requested =
                DeviceOwnerDecision.restrictions(
                    profile = profile,
                    lockDebugging = true,
                    lockFactoryReset = true,
                    privateDnsEnabled = true,
                    vpnEnabled = true,
                    tetheringLocked = true,
                    sdkInt = 35,
                )
            assertTrue(requested.all { it in DeviceOwnerDecision.allRestrictions() })
        }
    }

    @Test
    fun `location settings are refused unless the policy needs them`() {
        // R5-05. The STRICT profile used to leave `DISALLOW_CONFIG_LOCATION` unset, so a child
        // could switch the sensor off and the diary's location line simply stopped while the
        // policy still looked enforced. The mirror image is just as wrong: taking the settings
        // screen away from a phone whose only fix lives in those settings makes the guard
        // unfixable by the person holding the phone.
        val strictWithoutLocation =
            DeviceOwnerDecision.restrictions(HardeningProfile.STRICT, false, false, locationRequired = false)
        assertTrue(strictWithoutLocation.contains(DeviceOwnerRestrictions.CONFIG_LOCATION))

        val strictWithLocation =
            DeviceOwnerDecision.restrictions(HardeningProfile.STRICT, false, false, locationRequired = true)
        assertFalse(strictWithLocation.contains(DeviceOwnerRestrictions.CONFIG_LOCATION))

        // STANDARD does not take the settings screen at all, whatever the categories are.
        listOf(false, true).forEach { required ->
            val standard =
                DeviceOwnerDecision.restrictions(HardeningProfile.STANDARD, false, false, locationRequired = required)
            assertFalse(standard.contains(DeviceOwnerRestrictions.CONFIG_LOCATION))
        }
    }

    @Test
    fun `background location counts as requiring location`() {
        // The permission grant and the restriction read the same predicate; the background
        // category has to be in it or a phone asked only for background fixes would lose the
        // settings screen that can restore them.
        assertTrue(DeviceOwnerDecision.requiresLocation(setOf("location")))
        assertTrue(DeviceOwnerDecision.requiresLocation(setOf("location_precise")))
        assertTrue(DeviceOwnerDecision.requiresLocation(setOf("location_background")))
        assertFalse(DeviceOwnerDecision.requiresLocation(setOf("notification_text", "comms")))
        assertFalse(DeviceOwnerDecision.requiresLocation(emptySet()))
    }

    @Test
    fun `required mutation aggregation fails closed on any failed control`() {
        assertTrue(DeviceOwnerPolicyController.allRequiredMutationsApplied(listOf(true, true, true)))
        assertFalse(DeviceOwnerPolicyController.allRequiredMutationsApplied(listOf(true, false, true)))
    }
}
