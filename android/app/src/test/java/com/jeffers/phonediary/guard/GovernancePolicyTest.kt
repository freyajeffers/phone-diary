package com.jeffers.phonediary.guard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

class GovernancePolicyTest {
    @Test
    fun `suspension excludes Phone Diary launcher dialer and IME`() {
        assertEquals(
            setOf("com.example.game"),
            PackageSuspensionController.safeTargets(
                candidates = setOf("com.example.game", "com.jeffers.phonediary", "com.android.dialer", "com.android.inputmethod"),
                phoneDiaryPackage = "com.jeffers.phonediary",
                launcherPackage = "com.android.launcher",
                dialerPackage = "com.android.dialer",
                imePackages = setOf("com.android.inputmethod"),
                emergencyPackages = emptySet(),
            ),
        )
    }

    @Test
    fun `focus mode always keeps Phone Diary and emergency packages`() {
        assertEquals(
            setOf("com.jeffers.phonediary", "com.example.study", "com.android.dialer"),
            FocusModeController.safeAllowlist(
                requested = setOf("com.example.study"),
                phoneDiaryPackage = "com.jeffers.phonediary",
                emergencyPackages = setOf("com.android.dialer"),
            ),
        )
    }

    @Test
    fun `device owner enforcement selects native suspension only after lifecycle gate`() {
        assertEquals(
            DeviceOwnerRuntimePolicy.Enforcement.NATIVE_SUSPEND,
            DeviceOwnerRuntimePolicy.enforcement(
                isOwner = true,
                phase1Verified = true,
                mode = com.jeffers.phonediary.data.ManagedDevicePolicy.EnforcementMode.SUSPEND,
                blocked = true,
            ),
        )
        assertEquals(
            DeviceOwnerRuntimePolicy.Enforcement.NATIVE_SUSPEND,
            DeviceOwnerRuntimePolicy.enforcement(
                isOwner = true,
                phase1Verified = true,
                mode = com.jeffers.phonediary.data.ManagedDevicePolicy.EnforcementMode.HYBRID,
                blocked = true,
            ),
        )
        assertEquals(
            DeviceOwnerRuntimePolicy.Enforcement.OVERLAY,
            DeviceOwnerRuntimePolicy.enforcement(
                isOwner = true,
                phase1Verified = false,
                mode = com.jeffers.phonediary.data.ManagedDevicePolicy.EnforcementMode.SUSPEND,
                blocked = true,
            ),
        )
    }

    @Test
    fun `focus runtime enters and exits only for an eligible managed activity`() {
        assertEquals(
            DeviceOwnerRuntimePolicy.FocusAction.ENTER,
            DeviceOwnerRuntimePolicy.focusAction(true, true, true, false),
        )
        assertEquals(
            DeviceOwnerRuntimePolicy.FocusAction.EXIT,
            DeviceOwnerRuntimePolicy.focusAction(true, true, false, true),
        )
        assertEquals(
            DeviceOwnerRuntimePolicy.FocusAction.NONE,
            DeviceOwnerRuntimePolicy.focusAction(false, true, true, false),
        )
    }

    @Test
    fun `explicit parent unlock overrides a stale policy action`() {
        assertEquals(
            DeviceOwnerRuntimePolicy.FocusAction.EXIT,
            DeviceOwnerRuntimePolicy.applyFocusCommand("exit", DeviceOwnerRuntimePolicy.FocusAction.NONE),
        )
        assertEquals(
            DeviceOwnerRuntimePolicy.FocusAction.ENTER,
            DeviceOwnerRuntimePolicy.applyFocusCommand(null, DeviceOwnerRuntimePolicy.FocusAction.ENTER),
        )
    }

    @Test
    fun `policy removal clears native suspension even when no budget remains`() {
        assertTrue(
            DeviceOwnerRuntimePolicy.shouldClearNativeSuspension(
                paused = false,
                bedtimeActive = false,
                overBudget = false,
            ),
        )
        assertFalse(
            DeviceOwnerRuntimePolicy.shouldClearNativeSuspension(
                paused = true,
                bedtimeActive = false,
                overBudget = false,
            ),
        )
    }

    @Test
    fun `paused or over-budget apps remain blocked until the native state is cleared`() {
        assertTrue(BlockReleasePolicy.shouldRemainBlocked(paused = true, usedSeconds = 0, budgetSeconds = 60))
        assertTrue(BlockReleasePolicy.shouldRemainBlocked(paused = false, usedSeconds = 60, budgetSeconds = 60))
        assertFalse(BlockReleasePolicy.shouldRemainBlocked(paused = false, usedSeconds = 59, budgetSeconds = 60))
    }

    @Test
    fun `schedule boundary remains valid across spring DST gap`() {
        val zone = ZoneId.of("America/Los_Angeles")
        val beforeGap = ZonedDateTime.of(LocalDate.of(2026, 3, 8), LocalTime.of(1, 30), zone)
        val boundary = ScheduleEvaluator.nextBoundary(beforeGap, LocalTime.of(1, 0), LocalTime.of(3, 30))

        assertEquals(LocalTime.of(3, 30), boundary.toLocalTime())
        assertTrue(boundary.isAfter(beforeGap))
    }

    @Test
    fun `native governance recognises bedtime as a blocking window`() {
        val window =
            com.jeffers.phonediary.data.ManagedDevicePolicy.DailyWindow(
                start = LocalTime.of(22, 0),
                end = LocalTime.of(7, 0),
            )

        assertTrue(
            DeviceOwnerRuntimePolicy.isWindowActive(
                now = ZonedDateTime.of(LocalDate.of(2026, 12, 2), LocalTime.of(23, 0), ZoneId.of("UTC")),
                window = window,
            ),
        )
        assertFalse(
            DeviceOwnerRuntimePolicy.isWindowActive(
                now = ZonedDateTime.of(LocalDate.of(2026, 12, 2), LocalTime.of(8, 0), ZoneId.of("UTC")),
                window = window,
            ),
        )
    }
}
