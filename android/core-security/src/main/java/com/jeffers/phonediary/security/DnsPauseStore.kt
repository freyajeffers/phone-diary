package com.jeffers.phonediary.security

import android.content.Context
import android.content.SharedPreferences

/**
 * The one window a `dns_pause_15m` code opens, on disk, across a process restart.
 *
 * The pause a break-glass code buys is fifteen minutes of Private DNS being released. The
 * release itself is a Device Owner write that lives in `:feature-admin`, but *how long* is a
 * question this module can answer on its own, and it has to survive the process: the block
 * screen is dismissed after a redemption, the guard service can be killed, and the phone can
 * sit in a pocket for the whole quarter of an hour. A deadline held in memory would end the
 * pause the moment the screen closed, or never end it at all.
 *
 * Two clocks, and the reason for each:
 *
 *  - `elapsedRealtime` is monotonic inside one boot and is the only clock a child cannot move
 *    by changing the date. It is the deadline.
 *  - `elapsedRealtime` restarts at every reboot, so the deadline is filed under the
 *    [BootCount] it was measured on. A pause read after a restart is not "still running" and
 *    is not "expired by the wall clock" either: it is a pause about a clock that no longer
 *    exists, and [remaining] answers zero for it so the caller resumes the locked host.
 *
 * Expiry is a property of the stored value, not of a timer: [remaining] can be asked at any
 * moment, from any process, and the worker that resumes DNS asks the same question. A pause
 * that outlives its process therefore ends on the first look after the deadline rather than on
 * a callback that may never run.
 */
data class DnsPauseWindow(
    /** `elapsedRealtime` at which the window started. */
    val startedElapsedMs: Long,
    /** How long the window may last: the code's own fifteen minutes, never a caller's more. */
    val budgetMs: Long,
    /** The boot [startedElapsedMs] was measured on, or [BootCount.UNKNOWN]. */
    val bootCount: Long,
    /** The scope that opened it, for the receipt. Not a secret. */
    val scope: String = SCOPE,
) {
    /** The monotonic instant this window closes. */
    val deadlineElapsedMs: Long get() = startedElapsedMs + budgetMs

    /**
     * Millis left at [nowElapsedMs] on [nowBootCount], clamped to `0..budgetMs`.
     *
     * Zero is the answer for a different boot, for a clock that went backwards, and for a
     * window that has run out: all three mean "there is nothing left to wait for", and the
     * caller's next move in every one of them is to put the locked host back.
     */
    fun remaining(
        nowElapsedMs: Long,
        nowBootCount: Long,
    ): Long {
        if (bootCount < 0L || bootCount != nowBootCount) return 0L
        return (deadlineElapsedMs - nowElapsedMs).coerceIn(0L, budgetMs)
    }

    fun isOpen(
        nowElapsedMs: Long,
        nowBootCount: Long,
    ): Boolean = remaining(nowElapsedMs, nowBootCount) > 0L

    companion object {
        /** The scope this window belongs to; the subkey's info string, kept byte for byte. */
        const val SCOPE = "dns_pause_15m"

        /** The window a code asks for. Exactly fifteen minutes, and never more. */
        const val BREAK_GLASS_MS = 15L * 60L * 1000L
    }
}

/**
 * Where the open window is kept: three preference keys, written synchronously.
 *
 * `commit()`, not `apply()`: the window is the record that a code was spent, and the caller
 * applies the DNS release only after [save] returns true. A window still in memory when the
 * process died would be a pause nobody can see and nobody can end.
 *
 * Takes the preferences rather than a `Context` so the rules can be tested on the JVM, like
 * [com.jeffers.phonediary.guard.PauseStore] and `FocusReleaseStore`.
 */
class DnsPauseStore(
    private val prefs: SharedPreferences,
) {
    constructor(context: Context) :
        this(context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE))

    /** The stored window, or null when nothing is paused. */
    fun load(): DnsPauseWindow? {
        if (!prefs.contains(KEY_STARTED)) return null
        val budget = prefs.getLong(KEY_BUDGET, 0L)
        if (budget <= 0L) return null
        return DnsPauseWindow(
            startedElapsedMs = prefs.getLong(KEY_STARTED, 0L),
            budgetMs = budget.coerceAtMost(DnsPauseWindow.BREAK_GLASS_MS),
            bootCount = prefs.getLong(KEY_BOOT, BootCount.UNKNOWN),
        )
    }

    /** What is left of the stored window, or zero. The one question callers ask. */
    fun remaining(
        nowElapsedMs: Long,
        nowBootCount: Long,
    ): Long = load()?.remaining(nowElapsedMs, nowBootCount) ?: 0L

    /**
     * Records the window and answers whether it is on disk.
     *
     * A second call never shortens an open window and never extends one past a window that
     * is already open: the longer deadline wins, because a parent who types two codes in a
     * row asked for the pause twice and the phone honours the promise it already made.
     */
    fun save(
        window: DnsPauseWindow,
        nowElapsedMs: Long,
        nowBootCount: Long,
    ): Boolean {
        val open = load()?.takeIf { it.isOpen(nowElapsedMs, nowBootCount) }
        val chosen = if (open != null && open.deadlineElapsedMs >= window.deadlineElapsedMs) open else window
        return prefs
            .edit()
            .putLong(KEY_STARTED, chosen.startedElapsedMs)
            .putLong(KEY_BUDGET, chosen.budgetMs)
            .putLong(KEY_BOOT, chosen.bootCount)
            .commit()
    }

    /**
     * Drops the window when it has nothing left, and answers whether it dropped one.
     *
     * The one place the "is it over" question turns into "it is gone": an expired window, a
     * window from an earlier boot, and a window whose clock went backwards all have zero
     * remaining time, and all three mean the locked host should come back. An open window is
     * never touched, so a second code cannot spend the first one's promise.
     */
    fun takeExpired(
        nowElapsedMs: Long,
        nowBootCount: Long,
    ): Boolean {
        val window = load() ?: return false
        if (window.isOpen(nowElapsedMs, nowBootCount)) return false
        clear()
        return true
    }

    /** Drops the window; the pause is over, or was never really on. */
    fun clear() {
        prefs
            .edit()
            .remove(KEY_STARTED)
            .remove(KEY_BUDGET)
            .remove(KEY_BOOT)
            .apply()
    }

    private companion object {
        const val PREFERENCES = "dns_pause_window"
        const val KEY_STARTED = "started_elapsed_ms"
        const val KEY_BUDGET = "budget_ms"
        const val KEY_BOOT = "boot_count"
    }
}
