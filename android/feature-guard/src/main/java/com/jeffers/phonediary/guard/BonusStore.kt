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

    /** Same day scope, separate namespace: a floor is seconds of usage, not minutes granted. */
    private fun floorKey(
        date: String,
        packageName: String,
    ) = "$date|floor|$packageName"

    /**
     * Records a parent's yes.
     *
     * [usedSeconds] is usage today at the moment of the grant. It is stored as a floor so
     * the grant is worth its full minutes even when the child asks from the block screen
     * with the day already spent — see [Allowance] for why adding to the limit alone is
     * the wrong arithmetic.
     */
    fun addGrant(
        packageName: String,
        minutes: Int,
        usedSeconds: Int = 0,
        zone: ZoneId = ZoneId.systemDefault(),
    ) {
        if (minutes <= 0) return
        val date = LocalDate.now(zone).toString()
        val floor = maxOf(floorToday(packageName, zone), Allowance.floorForGrant(usedSeconds, minutes))
        prefs
            .edit()
            .putInt(key(date, packageName), bonusToday(packageName, zone) + minutes)
            .putInt(floorKey(date, packageName), floor)
            .apply()
        pruneOlderThan(date)
    }

    fun bonusToday(
        packageName: String,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Int = prefs.getInt(key(LocalDate.now(zone).toString(), packageName), 0)

    /** Usage this app must reach before today's grants are spent. */
    fun floorToday(
        packageName: String,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Int = prefs.getInt(floorKey(LocalDate.now(zone).toString(), packageName), 0)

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
