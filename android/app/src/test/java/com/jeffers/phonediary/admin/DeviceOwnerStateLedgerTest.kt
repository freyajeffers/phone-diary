package com.jeffers.phonediary.admin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceOwnerStateLedgerTest {
    @Test
    fun `first package baseline wins when a policy is applied repeatedly`() {
        val initial =
            DeviceOwnerPackageBaseline(
                packageName = "com.example.reader",
                hidden = false,
                uninstallBlocked = true,
                suspended = false,
                userControlDisabled = false,
            )
        val later = initial.copy(hidden = true, uninstallBlocked = false, suspended = true)

        val merged = DeviceOwnerStateLedger.mergePackageBaselines(listOf(initial), listOf(later))

        assertEquals(listOf(initial), merged)
    }

    @Test
    fun `new package baselines are added without changing existing ownership`() {
        val existing =
            DeviceOwnerPackageBaseline(
                packageName = "com.example.reader",
                hidden = false,
                uninstallBlocked = false,
                suspended = true,
                userControlDisabled = false,
            )
        val added =
            DeviceOwnerPackageBaseline(
                packageName = "com.example.game",
                hidden = true,
                uninstallBlocked = false,
                suspended = false,
                userControlDisabled = true,
            )

        val merged = DeviceOwnerStateLedger.mergePackageBaselines(listOf(existing), listOf(added))

        assertEquals(listOf(existing, added), merged)
    }

    @Test
    fun `offboarding targets only captured package baselines except Phone Diary`() {
        assertEquals(
            setOf("com.example.suspended"),
            DeviceOwnerStateLedger.packageControlTargets(
                installedPackages = setOf("com.example.hidden", "com.example.suspended", "com.jeffers.phonediary"),
                baselinePackages = setOf("com.example.suspended"),
                applicationId = "com.jeffers.phonediary",
            ),
        )
    }

    @Test
    fun `restriction restore plan touches only restrictions owned by Phone Diary`() {
        val managed =
            setOf(
                DeviceOwnerRestrictions.SAFE_BOOT,
                DeviceOwnerRestrictions.DEBUGGING_FEATURES,
            )
        val baseline = setOf(DeviceOwnerRestrictions.SAFE_BOOT)
        val current =
            setOf(
                DeviceOwnerRestrictions.DEBUGGING_FEATURES,
                "no_unrelated_restriction",
            )

        val plan = DeviceOwnerStateLedger.restrictionRestorePlan(current, baseline, managed)

        assertEquals(setOf(DeviceOwnerRestrictions.DEBUGGING_FEATURES), plan.clear)
        assertEquals(setOf(DeviceOwnerRestrictions.SAFE_BOOT), plan.restore)
        assertTrue(plan.clear.intersect(baseline).isEmpty())
        assertFalse(plan.clear.contains("no_unrelated_restriction"))
        assertFalse(plan.restore.contains(DeviceOwnerRestrictions.DEBUGGING_FEATURES))
    }

    @Test
    fun `legacy restriction baseline expands for newly managed controls`() {
        val migrated =
            policyBaselineState(
                DeviceOwnerManagedState(
                    baselineRestrictions = setOf("old_restriction"),
                    managedRestrictions = setOf("old_restriction"),
                    restrictionsCaptured = true,
                ),
                observedRestrictions = setOf("new_restriction"),
                requestedManagedRestrictions = setOf("old_restriction", "new_restriction"),
            )

        assertEquals(
            setOf("old_restriction", "new_restriction"),
            migrated.baselineRestrictions,
        )
        assertEquals(
            setOf("old_restriction", "new_restriction"),
            migrated.managedRestrictions,
        )
        val plan =
            DeviceOwnerStateLedger.restrictionRestorePlan(
                current = setOf("old_restriction"),
                baseline = migrated.baselineRestrictions,
                managed = migrated.managedRestrictions,
            )
        assertEquals(setOf("new_restriction"), plan.restore)
        assertTrue(plan.clear.isEmpty())
    }

    @Test
    fun `empty package target capture records a complete empty baseline`() {
        val captured =
            packageBaselineCaptureState(
                DeviceOwnerManagedState(),
                emptySet(),
            )

        assertTrue(captured.packageBaselinesCaptured)
        assertTrue(
            DeviceOwnerStateLedger.baselinesReady(
                captured.copy(
                    restrictionsCaptured = true,
                    lockTaskCaptured = true,
                    lockTaskFeaturesCaptured = true,
                    autoTimeCaptured = true,
                    autoTimeZoneCaptured = true,
                    privateDnsCaptured = true,
                    vpnCaptured = true,
                    frpCaptured = true,
                    systemAppsCaptured = true,
                ),
                requireUserControl = false,
            ),
        )
    }

    @Test
    fun `baseline readiness rejects partial captures before any mutation`() {
        assertFalse(DeviceOwnerStateLedger.baselinesReady(DeviceOwnerManagedState(), requireUserControl = true))
        val complete =
            DeviceOwnerManagedState(
                restrictionsCaptured = true,
                userControlCaptured = true,
                lockTaskCaptured = true,
                lockTaskFeaturesCaptured = true,
                autoTimeCaptured = true,
                autoTimeZoneCaptured = true,
                privateDnsCaptured = true,
                vpnCaptured = true,
                frpCaptured = true,
                systemAppsCaptured = true,
                packageBaselinesCaptured = true,
            )
        assertTrue(DeviceOwnerStateLedger.baselinesReady(complete, requireUserControl = true))
        assertTrue(
            DeviceOwnerStateLedger.baselinesReady(
                complete.copy(userControlCaptured = false),
                requireUserControl = false,
            ),
        )
        assertFalse(
            DeviceOwnerStateLedger.baselinesReady(
                complete.copy(packageBaselinesCaptured = false),
                requireUserControl = true,
            ),
        )
    }

    @Test
    fun `unsupported FRP is not treated as a required restoration mutation`() {
        assertFalse(
            DeviceOwnerManagedState(frpCaptured = true, frpSupported = false).requiresFrpRestore(),
        )
        assertTrue(
            DeviceOwnerManagedState(frpCaptured = true, frpSupported = true).requiresFrpRestore(),
        )
    }
}
