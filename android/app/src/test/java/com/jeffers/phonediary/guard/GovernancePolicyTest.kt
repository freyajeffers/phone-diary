package com.jeffers.phonediary.guard

import com.jeffers.phonediary.allMainSources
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
                dialerPackages = setOf("com.android.dialer"),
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
    fun `device owner enforcement selects native suspension for an eligible managed owner`() {
        assertEquals(
            DeviceOwnerRuntimePolicy.Enforcement.NATIVE_SUSPEND,
            DeviceOwnerRuntimePolicy.enforcement(
                isOwner = true,
                mode = com.jeffers.phonediary.data.ManagedDevicePolicy.EnforcementMode.SUSPEND,
                blocked = true,
            ),
        )
        assertEquals(
            DeviceOwnerRuntimePolicy.Enforcement.NATIVE_SUSPEND,
            DeviceOwnerRuntimePolicy.enforcement(
                isOwner = true,
                mode = com.jeffers.phonediary.data.ManagedDevicePolicy.EnforcementMode.HYBRID,
                blocked = true,
            ),
        )
        assertEquals(
            DeviceOwnerRuntimePolicy.Enforcement.OVERLAY,
            DeviceOwnerRuntimePolicy.enforcement(
                isOwner = true,
                mode = com.jeffers.phonediary.data.ManagedDevicePolicy.EnforcementMode.SUSPEND,
                blocked = false,
            ),
        )
    }

    @Test
    fun `focus runtime enters and exits only for an eligible managed activity`() {
        assertEquals(
            DeviceOwnerRuntimePolicy.FocusAction.ENTER,
            DeviceOwnerRuntimePolicy.focusAction(true, true, false),
        )
        assertEquals(
            DeviceOwnerRuntimePolicy.FocusAction.EXIT,
            DeviceOwnerRuntimePolicy.focusAction(true, false, true),
        )
        assertEquals(
            DeviceOwnerRuntimePolicy.FocusAction.NONE,
            DeviceOwnerRuntimePolicy.focusAction(false, true, false),
        )
    }

    /**
     * R9-AN-02: no intent extra may decide whether the phone is in Lock Task.
     *
     * The bypass was a string, so the guard is a scan for the string: an Activity handed
     * `FOCUS_ACTION=exit` left Lock Task even mid-bedtime, and any app able to start this
     * Activity could send it. The action is now computed from the stored policy alone, and a
     * re-introduction of the extra — under any name that reads an intent for it — fails here
     * rather than in a field report.
     */
    @Test
    fun `no main source reads a focus action from an intent`() {
        val offenders =
            allMainSources()
                .filter { file -> file.readText().contains("FOCUS_ACTION") }
                .map { it.path }

        assertTrue("a focus-action intent extra came back in $offenders", offenders.isEmpty())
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
