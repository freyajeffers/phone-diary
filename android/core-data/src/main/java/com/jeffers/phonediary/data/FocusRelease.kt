package com.jeffers.phonediary.data

import android.content.Context
import android.content.SharedPreferences

/**
 * A parent-authorised window in which the phone may leave Lock Task.
 *
 * The break-glass `exit_focus` code has to be able to end focus from the block screen, and
 * there is no device-owner call that stops another activity's lock task: `stopLockTask()` is
 * an `Activity` method, and the activity that started the lock is the only one that can end
 * it. So the code does not fake the API. It releases the *decision* — the next lifecycle
 * boundary, which is where the coordinator already calls `startLockTask`/`stopLockTask`,
 * then computes "focus is off" and performs the stop on its own (R12-A1-07).
 *
 * Bounded and self-expiring on purpose: a release is a parent saying "not now", not a switch
 * that stays off. The window is measured on the trusted clock the rest of the day plan uses,
 * so moving the wall clock forward does not shorten it and does not extend it either.
 */
object FocusRelease {
    /** The most a release may last, whatever a caller asks for. */
    const val MAX_MINUTES: Int = 120

    /** True while a release is still in force. */
    fun active(
        untilMillis: Long,
        nowMillis: Long,
    ): Boolean = untilMillis > nowMillis

    /** The deadline a release of [minutes] would carry, clamped to a sane window. */
    fun until(
        nowMillis: Long,
        minutes: Int,
    ): Long = nowMillis + minutes.coerceIn(1, MAX_MINUTES).toLong() * 60_000L
}

/**
 * Durable state for [FocusRelease]; a timestamp and nothing else.
 *
 * Takes the preferences rather than a `Context` so its behaviour can be tested on the JVM,
 * like [com.jeffers.phonediary.guard.PauseStore]: this repository has no Robolectric, and
 * "a release is never shortened by a second code" is a rule worth a test.
 */
class FocusReleaseStore(
    private val preferences: SharedPreferences,
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences("focus_release", Context.MODE_PRIVATE),
    )

    fun untilMillis(): Long = preferences.getLong(KEY_UNTIL, 0L)

    fun active(nowMillis: Long): Boolean = FocusRelease.active(untilMillis(), nowMillis)

    /** Records a release of [minutes], never shorter than one already in force. */
    fun release(
        nowMillis: Long,
        minutes: Int = DEFAULT_MINUTES,
    ) {
        val deadline = FocusRelease.until(nowMillis, minutes)
        if (deadline <= untilMillis()) return
        preferences.edit().putLong(KEY_UNTIL, deadline).apply()
    }

    fun clear() {
        preferences.edit().remove(KEY_UNTIL).apply()
    }

    companion object {
        /** Long enough to finish what the parent unlocked the phone for, and no longer. */
        const val DEFAULT_MINUTES: Int = 30
        private const val KEY_UNTIL = "released_until_millis"
    }
}
