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
    fun `overnight schedule spans midnight and returns exact next boundary`() {
        val zone = ZoneId.of("America/Los_Angeles")
        val start = ZonedDateTime.of(LocalDate.of(2026, 12, 1), LocalTime.of(22, 0), zone)
        val during = start.plusHours(2)
        val after = ZonedDateTime.of(LocalDate.of(2026, 12, 2), LocalTime.of(7, 1), zone)

        assertTrue(ScheduleEvaluator.isActive(during, LocalTime.of(22, 0), LocalTime.of(7, 0)))
        assertFalse(ScheduleEvaluator.isActive(after, LocalTime.of(22, 0), LocalTime.of(7, 0)))
        assertEquals(start.plusHours(9), ScheduleEvaluator.nextBoundary(during, LocalTime.of(22, 0), LocalTime.of(7, 0)))
    }
}
