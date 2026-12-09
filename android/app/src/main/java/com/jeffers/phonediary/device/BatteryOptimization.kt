package com.jeffers.phonediary.device

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings

/**
 * Whether Android will let this phone stay quiet while the screen is off.
 *
 * A phone that is not exempt is not broken: the diary still records while it is used, and
 * the next sync still uploads. What it loses is the work that happens with the app closed —
 * the overnight sync, the write of an unsent queue, the guard's own wake-ups — because the
 * platform, or the manufacturer's battery manager, is free to stop the process at any time.
 * Nothing in the app can tell "paused by Android" apart from "nothing happened", which is
 * why the answer belongs on the child's home screen next to the other things that stop
 * enforcement, rather than in a README.
 *
 * The request is the platform's own dialog: [Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS]
 * names this package, so the exemption is granted to Phone Diary and nothing else. Where an
 * image has dropped that screen, the button opens the battery list instead of doing nothing.
 */
enum class BatteryStanding {
    /** Android has been told to leave this app alone; the card draws nothing. */
    UNRESTRICTED,

    /** Android may stop the app when the screen is off. */
    OPTIMIZED,

    /** The reading failed. Treated like [OPTIMIZED] for guidance, never reported as exempt. */
    UNKNOWN,
}

object BatteryOptimization {
    /** The decision, separated from the read so it can be tested without a platform. */
    fun standing(ignoring: Boolean?): BatteryStanding =
        when (ignoring) {
            true -> BatteryStanding.UNRESTRICTED
            false -> BatteryStanding.OPTIMIZED
            null -> BatteryStanding.UNKNOWN
        }

    /** An unproven exemption is guidance; only a proven one is silence. */
    fun shouldShowGuidance(standing: BatteryStanding): Boolean = standing != BatteryStanding.UNRESTRICTED

    /**
     * The screen the button should open.
     *
     * The per-app dialog is what a child can answer in one tap; the list screen is the
     * fallback for images that dropped it, and both are better than a press that starts no
     * activity at all.
     */
    fun requestAction(perAppScreenResolves: Boolean): String {
        if (perAppScreenResolves) return Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
        return Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
    }

    fun read(context: Context): BatteryStanding =
        runCatching {
            val manager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (manager == null) {
                BatteryStanding.UNKNOWN
            } else {
                standing(manager.isIgnoringBatteryOptimizations(context.packageName))
            }
        }.getOrDefault(BatteryStanding.UNKNOWN)

    fun requestIntent(context: Context): Intent {
        val direct =
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                .setData(Uri.parse("package:${context.packageName}"))
        val resolves =
            runCatching {
                context.packageManager.resolveActivity(direct, PackageManager.MATCH_DEFAULT_ONLY) != null
            }.getOrDefault(false)
        return if (requestAction(resolves) == Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS) {
            direct
        } else {
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        }
    }
}
