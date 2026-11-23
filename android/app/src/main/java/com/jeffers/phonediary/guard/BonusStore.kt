package com.jeffers.phonediary.guard

import android.content.Context
import java.time.LocalDate
import java.time.ZoneId

/**
 * Minutes granted for today, per package.
 *
 * A parent's "yes" arrives as a `bonus_time` command, and the guard adds it to
 * the daily limit for that app. Kept separate from [UsageLedger] because one is
 * time spent and the other is allowance granted: mixing them would let a granted
 * bonus be mistaken for usage, and vice versa.
 *
 * Scoped to a date, so yesterday's generosity is not inherited by tomorrow.
 */
class BonusStore(
    context: Context,
) {
    private val prefs = context.getSharedPreferences("bonus_ledger", Context.MODE_PRIVATE)

    private fun key(
        date: String,
        packageName: String,
    ) = "$date|$packageName"

    fun addGrant(
        packageName: String,
        minutes: Int,
        zone: ZoneId = ZoneId.systemDefault(),
    ) {
        if (minutes <= 0) return
        val date = LocalDate.now(zone).toString()
        val k = key(date, packageName)
        prefs.edit().putInt(k, bonusToday(packageName, zone) + minutes).apply()
        pruneOlderThan(date)
    }

    fun bonusToday(
        packageName: String,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Int = prefs.getInt(key(LocalDate.now(zone).toString(), packageName), 0)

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
