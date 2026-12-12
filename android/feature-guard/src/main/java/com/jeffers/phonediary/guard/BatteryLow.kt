package com.jeffers.phonediary.guard

import android.content.Context

/**
 * The last thing a dying phone says.
 *
 * A phone at 3% goes dark, and for the next morning every screen a parent has shows a
 * silence with no explanation. Nothing was wrong: the battery died before the next sync
 * window. Left alone, that silence is indistinguishable from a phone that was switched off
 * on purpose, and the family is told a device is silent when it is simply flat.
 *
 * So the system's own low-battery broadcast triggers one more sync — a last sentence before
 * the phone stops talking.
 *
 * Why the broadcast rather than a measured 5%: `ACTION_BATTERY_LOW` is what the platform
 * fires when it judges the battery low, and by the time a phone is actually at 5% it may
 * already be gone. Waiting for a number the phone might never reach would be a guard that
 * only works on phones that did not need it. [percent] is still read, because the broadcast
 * also arrives when a low battery *recovers* to a different level and the health check
 * benefits from the number.
 *
 * Nothing here is a security control: a phone at 1% still uploads, and a phone that is dead
 * is still dead. It exists so the silence after a flat battery has a cause the parent can
 * read.
 */
object BatteryLow {
    /** The prefs name; the same `inventory` file the collector already uses. */
    const val PREFS = "inventory"

    private const val KEY_LAST_GASP_AT = "battery_last_gasp_at"

    /**
     * The shortest gap between two last-gasp syncs.
     *
     * A phone can cross the low-battery line several times on a charger — plugged in at 4%,
     * pulled at 9%, low again at 4% — and each crossing is the same flat battery, not three
     * separate events. Ten minutes is long enough to swallow that cycle and short enough
     * that a genuinely long day off the charger can still get a final word.
     */
    const val MIN_GAP_MILLIS = 10 * 60 * 1000L

    /**
     * Battery level as a whole percent, or null when the broadcast did not carry one.
     *
     * `scale` is the broadcast's own denominator and is not always 100, which is why it is
     * passed rather than assumed.
     */
    fun percent(
        level: Int,
        scale: Int,
    ): Int? {
        if (scale <= 0 || level < 0) return null
        return ((level.coerceAtMost(scale) * 100.0) / scale).toInt()
    }

    /**
     * Whether this crossing deserves a sync.
     *
     * An unreadable level still syncs: the broadcast itself is the signal, and refusing to
     * act on a malformed extra would turn a dying phone silent over a parsing detail. A
     * last-gasp time in the future is a clock that moved, not a sync that already happened,
     * so it counts as "never" — otherwise a wrong clock would silence the phone for as long
     * as it stayed wrong. Writing the current time on the next sync corrects it.
     */
    fun shouldSync(
        lastGaspAtMillis: Long,
        now: Long,
        minGapMillis: Long = MIN_GAP_MILLIS,
    ): Boolean {
        val elapsed = now - lastGaspAtMillis
        return lastGaspAtMillis <= 0L || elapsed < 0L || elapsed >= minGapMillis
    }

    fun lastGaspAt(context: Context): Long =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_GASP_AT, 0L)

    fun markSynced(
        context: Context,
        now: Long = System.currentTimeMillis(),
    ) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_GASP_AT, now)
            .apply()
    }
}
