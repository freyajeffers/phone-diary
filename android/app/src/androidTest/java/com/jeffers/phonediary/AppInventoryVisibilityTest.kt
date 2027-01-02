package com.jeffers.phonediary

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.jeffers.phonediary.apps.AppInventory
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The app list a parent writes limits against.
 *
 * The assertion is an invariant, not a number, because the number belongs to the handset:
 * every package the app itself can resolve as launchable must appear in what it reports.
 * Dropping the `queryIntentActivities` source regresses this on any phone whose installed
 * packages are filtered more tightly than its launcher query (the Waydroid image happens
 * to resolve the same 13 either way, so only a real handset exercises the gap).
 */
@RunWith(AndroidJUnit4::class)
class AppInventoryVisibilityTest {
    @Test
    fun everyLaunchableAppIsReported() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val pm = context.packageManager

        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val launchable =
            pm
                .queryIntentActivities(launcher, PackageManager.ResolveInfoFlags.of(0))
                .mapNotNull { it.activityInfo?.packageName }
                .filter { it != context.packageName }
                .toSet()

        val reported = AppInventory.collect(context).map { it.packageName }.toSet()
        val missing = launchable - reported

        assertTrue(
            "reported ${reported.size} of ${launchable.size} launchable packages; " +
                "missing ${missing.size}: ${missing.take(5)}",
            missing.isEmpty(),
        )
        assertTrue(
            "an empty inventory is not a pass: ${reported.size} reported",
            reported.isNotEmpty(),
        )

        // Printed so a run on a real handset records the number the Phase A gate asks
        // about ("≥ 20 apps"), which cannot be inferred from this image's 13.
        println("PD_INVENTORY_TEST reported=${reported.size} launchable=${launchable.size}")
    }

    /** The list must not be a list of one device's apps: system apps belong in it too. */
    @Test
    fun systemAppsAreIncludedWhenTheyHaveIcons() {
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        val entries = AppInventory.collect(context)
        assertTrue(
            "no entry is marked as a system app; the flag is what the portal uses to " +
                "collapse noise, so it has to be set somewhere",
            entries.any { it.isSystem },
        )
    }
}
