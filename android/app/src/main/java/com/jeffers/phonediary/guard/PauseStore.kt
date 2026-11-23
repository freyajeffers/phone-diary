package com.jeffers.phonediary.guard

import android.content.Context

/**
 * Whether a parent has paused the device, and until when.
 *
 * A pause is time-boxed rather than open-ended: the `pause` command carries the
 * expiry it was issued with, so a phone cannot stay paused because a `resume`
 * was lost in transit. When the window elapses the pause lapses on its own,
 * which is the failure mode that favours the child.
 *
 * Pause applies to *managed* apps only — the ones with rules in the policy.
 * Emergency calling is not a managed app and is never paused, by design.
 */
class PauseStore(
    context: Context,
) {
    private val prefs = context.getSharedPreferences("pause_state", Context.MODE_PRIVATE)

    fun isPaused(now: Long = System.currentTimeMillis()): Boolean = prefs.getLong(KEY_UNTIL, 0L) > now

    fun pausedUntil(): Long = prefs.getLong(KEY_UNTIL, 0L)

    fun pauseUntil(epochMillis: Long) {
        prefs.edit().putLong(KEY_UNTIL, epochMillis).apply()
    }

    fun resume() {
        prefs.edit().remove(KEY_UNTIL).apply()
    }

    private companion object {
        const val KEY_UNTIL = "paused_until"
    }
}
