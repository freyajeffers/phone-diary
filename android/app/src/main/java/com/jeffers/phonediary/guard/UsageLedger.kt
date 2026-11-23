package com.jeffers.phonediary.guard

import android.content.Context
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

    private fun today(zone: ZoneId = ZoneId.systemDefault()): String = LocalDate.now(zone).toString()

    private fun key(
        date: String,
        packageName: String,
    ) = "$date|$packageName"

    fun addSeconds(
        packageName: String,
        seconds: Int,
        zone: ZoneId = ZoneId.systemDefault(),
    ) {
        if (seconds <= 0) return
        val date = today(zone)
        val k = key(date, packageName)
        prefs.edit().putInt(k, secondsToday(packageName, zone) + seconds).apply()
        pruneOlderThan(date)
    }

    fun secondsToday(
        packageName: String,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Int = prefs.getInt(key(today(zone), packageName), 0)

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
        val date = today(zone)
        prefs.edit().putInt(key(date, packageName), seconds).apply()
        pruneOlderThan(date)
    }

    /** Yesterday's keys are useless and would grow without bound. */
    private fun pruneOlderThan(date: String) {
        val stale = prefs.all.keys.filter { it.substringBefore('|') != date }
        if (stale.isEmpty()) return
        val editor = prefs.edit()
        stale.forEach { editor.remove(it) }
        editor.apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }
}
