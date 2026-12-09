package com.jeffers.phonediary.device

import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The battery-exemption question, reduced to a value.
 *
 * `PowerManager.isIgnoringBatteryOptimizations()` cannot be called from a JVM test, so the
 * decision it feeds — what the card says, and which screen the button opens — is separated
 * from the read. The read itself is a `runCatching` around one platform call, which is the
 * smallest untestable surface this card can have without Robolectric.
 */
class BatteryOptimizationTest {
    @Test
    fun `an exemption is unrestricted`() {
        assertEquals(BatteryStanding.UNRESTRICTED, BatteryOptimization.standing(ignoring = true))
    }

    @Test
    fun `a phone that is not exempt is optimized`() {
        assertEquals(BatteryStanding.OPTIMIZED, BatteryOptimization.standing(ignoring = false))
    }

    @Test
    fun `a failed read is unknown, never optimized`() {
        // "Unknown" is not a softer word for "optimized": one is shown as guidance that may
        // not be needed, the other would claim a fact the phone did not report.
        assertEquals(BatteryStanding.UNKNOWN, BatteryOptimization.standing(ignoring = null))
    }

    @Test
    fun `guidance is shown whenever the exemption is not proven`() {
        assertTrue(BatteryOptimization.shouldShowGuidance(BatteryStanding.UNKNOWN))
        assertTrue(BatteryOptimization.shouldShowGuidance(BatteryStanding.OPTIMIZED))
        assertFalse(BatteryOptimization.shouldShowGuidance(BatteryStanding.UNRESTRICTED))
    }

    @Test
    fun `the per-app screen is used when the phone has one`() {
        assertEquals(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            BatteryOptimization.requestAction(perAppScreenResolves = true),
        )
    }

    @Test
    fun `a phone without the per-app screen opens the battery list instead`() {
        // Some OEM images drop the direct request screen. Opening the list the user has to
        // search is worse than a dialog, but a button that starts no activity at all is worse
        // than both: it looks like the app is broken.
        assertEquals(
            Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
            BatteryOptimization.requestAction(perAppScreenResolves = false),
        )
    }

    @Test
    fun `the app declares the permission the exemption dialog needs`() {
        // Without this line in the manifest, ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
        // resolves to nothing and the home screen's button opens no screen at all — the one
        // failure mode this feature exists to remove. A source check catches the deletion;
        // the merged manifest is the APK's business.
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(
            manifest.contains("android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS"),
        )
    }
}
