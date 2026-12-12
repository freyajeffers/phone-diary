package com.jeffers.phonediary.data

import android.content.Context
import android.content.SharedPreferences
import java.time.Instant

/**
 * A parent's "just for now": one app, allowed until a stated moment.
 *
 * Why a separate store rather than a bonus: a bonus is minutes that count against usage and
 * stay spent forever, which is right for "fifteen more minutes of homework" and wrong for
 * "the whole of the school trip". An override is a window — the app is allowed while the
 * clock is inside it and blocked again the moment it is not, with nothing a child can keep.
 *
 * It never outranks bedtime or a parent's pause. Those are decisions about the whole phone
 * at a time, and a per-app window that silently undercut them would be a way to keep using
 * a phone the family has put down.
 */
class OverrideStore private constructor(
    private val prefs: SharedPreferences,
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE),
    )

    /** The moment this app's window closes, or 0 when it has none. */
    fun untilEpochMillis(packageName: String): Long = prefs.getLong(prefix(packageName), 0L)

    fun allow(
        packageName: String,
        untilEpochMillis: Long,
    ) {
        prefs
            .edit()
            .putLong(prefix(packageName), untilEpochMillis)
            .apply()
    }

    fun clear(packageName: String) {
        prefs
            .edit()
            .remove(prefix(packageName))
            .apply()
    }

    /** True while the window is open. An expired window is reported and forgotten. */
    fun active(
        packageName: String,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val until = untilEpochMillis(packageName)
        if (until <= 0L) return false
        if (until > now) return true
        clear(packageName)
        return false
    }

    fun activePackages(now: Long = System.currentTimeMillis()): Set<String> {
        val open = mutableSetOf<String>()
        prefs.all.keys.forEach { key ->
            if (!key.startsWith(PREFIX)) return@forEach
            val packageName = key.removePrefix(PREFIX)
            if (active(packageName, now)) open += packageName
        }
        return open
    }

    companion object {
        const val PREFS = "overrides"

        private const val PREFIX = "until_"

        private fun prefix(packageName: String): String = "$PREFIX$packageName"
    }
}

/** The arithmetic of an override window, away from Android so every edge has a test. */
object OverrideWindow {
    /** The shortest and longest window a parent may open, in minutes. */
    const val MIN_MINUTES = 1
    const val MAX_MINUTES = 24 * 60

    /** The default when a command names no length: the "one-hour school research" case. */
    const val DEFAULT_MINUTES = 60

    /**
     * A window's end from a requested length, clamped rather than refused.
     *
     * A command is a request that may already be in flight when a limit changes, so an
     * absurd number is read as "as long as this can be" instead of failing the whole
     * command: a parent who typed 600 has asked for a long window, not for an error.
     */
    fun until(
        minutes: Int?,
        now: Long = System.currentTimeMillis(),
    ): Long {
        val length = (minutes ?: DEFAULT_MINUTES).coerceIn(MIN_MINUTES, MAX_MINUTES)
        return now + length * 60_000L
    }

    /** Whole minutes still open, rounded up; 0 when closed. */
    fun remainingMinutes(
        untilEpochMillis: Long,
        now: Long = System.currentTimeMillis(),
    ): Int {
        val remaining = untilEpochMillis - now
        if (remaining <= 0L) return 0
        return ((remaining + 59_999L) / 60_000L).toInt()
    }

    /** The sentence the child's receipt shows for a window that has just been opened. */
    fun describe(
        untilEpochMillis: Long,
        zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
    ): String {
        val time = Instant.ofEpochMilli(untilEpochMillis).atZone(zone).toLocalTime()
        return "until $time"
    }
}
