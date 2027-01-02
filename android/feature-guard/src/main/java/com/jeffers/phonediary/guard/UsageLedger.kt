package com.jeffers.phonediary.guard

import android.content.Context
import android.os.SystemClock
import java.time.LocalDate
import java.time.ZoneId

/**
 * Foreground time tracked on the device, per package, per day.
 *
 * This exists because enforcement cannot wait for the server: a limit has to be
 * applied in the moment a child opens an app, and a sync happens every fifteen
 * minutes at best. The ledger is deliberately local-only and coarse — whole
 * seconds per package per day, pruned when the date changes, never uploaded
 * (the server gets the authoritative figures from UsageStatsManager).
 */
class UsageLedger(
    context: Context,
) {
    private val prefs = context.getSharedPreferences("usage_ledger", Context.MODE_PRIVATE)

    private fun currentDay(zone: ZoneId = ZoneId.systemDefault()): String {
        val reported = LocalDate.now(zone).toString()
        val storedDate = prefs.getString(KEY_DAY, null)
        val storedElapsed = prefs.getLong(KEY_DAY_ELAPSED, -1L)
        val stored =
            if (storedDate == null || storedElapsed < 0L) {
                null
            } else {
                UsageDay.Stored(storedDate, storedElapsed)
            }
        val elapsed = SystemClock.elapsedRealtime()
        val day = UsageDay.resolve(reported, stored, elapsed)
        if (day != storedDate || storedElapsed < 0L) {
            prefs
                .edit()
                .putString(KEY_DAY, day)
                .putLong(KEY_DAY_ELAPSED, elapsed)
                .apply()
        }
        return day
    }

    private fun key(
        date: String,
        packageName: String,
    ) = "$date|$packageName"

    companion object {
        private const val KEY_DAY = "day"
        private const val KEY_DAY_ELAPSED = "day_elapsed"
    }

    fun addSeconds(
        packageName: String,
        seconds: Int,
        zone: ZoneId = ZoneId.systemDefault(),
    ) {
        if (seconds <= 0) return
        val date = currentDay(zone)
        val k = key(date, packageName)
        prefs.edit().putInt(k, secondsToday(packageName, zone) + seconds).apply()
        pruneOlderThan(date)
    }

    fun secondsToday(
        packageName: String,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Int = prefs.getInt(key(currentDay(zone), packageName), 0)

    /** All per-package foreground seconds recorded for today. */
    fun allSecondsToday(zone: ZoneId = ZoneId.systemDefault()): Map<String, Int> {
        val prefix = "${currentDay(zone)}|"
        val totals = linkedMapOf<String, Int>()
        prefs.all.forEach { (storedKey, rawValue) ->
            if (!storedKey.startsWith(prefix)) return@forEach
            val seconds = (rawValue as? Number)?.toInt() ?: return@forEach
            if (seconds > 0) {
                totals[storedKey.removePrefix(prefix)] = seconds
            }
        }
        return totals
    }

    /**
     * The day these counters belong to.
     *
     * Exposed because anything else that promises "once a day" has to spend that promise
     * against the same day the seconds are counted into — otherwise a clock change buys a
     * second notice for the same allowance.
     */
    fun today(zone: ZoneId = ZoneId.systemDefault()): String = currentDay(zone)

    /**
     * Raises the recorded value to [seconds] if it is currently lower.
     *
     * Used to seed from UsageStatsManager: the platform knows about usage that
     * happened before this service was running (or before it was installed).
     * Never lowers the value, so a seed cannot erase time the guard itself
     * observed.
     */
    fun setAtLeast(
        packageName: String,
        seconds: Int,
        zone: ZoneId = ZoneId.systemDefault(),
    ) {
        if (seconds <= 0 || seconds <= secondsToday(packageName, zone)) return
        val date = currentDay(zone)
        prefs.edit().putInt(key(date, packageName), seconds).apply()
        pruneOlderThan(date)
    }

    /** Yesterday's keys are useless and would grow without bound. */
    private fun pruneOlderThan(date: String) {
        val keep = setOf(KEY_DAY, KEY_DAY_ELAPSED)
        val stale = prefs.all.keys.filter { it !in keep && it.substringBefore('|') != date }
        if (stale.isEmpty()) return
        val editor = prefs.edit()
        stale.forEach { editor.remove(it) }
        editor.apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }
}
