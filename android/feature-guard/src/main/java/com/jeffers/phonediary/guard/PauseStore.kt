package com.jeffers.phonediary.guard

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import com.jeffers.phonediary.security.BootCount
import com.jeffers.phonediary.security.TrustedClock

/**
 * Whether a parent has paused the device, and until when.
 *
 * A pause is time-boxed rather than open-ended: the `pause` command carries the
 * expiry it was issued with, so a phone cannot stay paused because a `resume`
 * was lost in transit. When the window elapses the pause lapses on its own,
 * which is the failure mode that favours the child.
 *
 * The deadline is stored twice: as the epoch instant the parent asked for, and
 * as an elapsed-time deadline measured against Android's monotonic clock. Only
 * the second one decides while the phone stays on the boot the pause began in,
 * so neither moving the clock forward nor back changes how long it lasts.
 *
 * Pause applies to *managed* apps only — the ones with rules in the policy.
 * Emergency calling is not a managed app and is never paused, by design.
 */
class PauseStore(
    private val prefs: SharedPreferences,
    /**
     * Which boot this is, as the platform counts them; [BootCount.UNKNOWN] when unreadable.
     *
     * Injected for the same reason the clock is: a store's rule about boots has to be
     * testable without a device, and a JVM test has no `Settings.Global`.
     */
    private val bootCount: () -> Long = { BootCount.UNKNOWN },
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences("pause_state", Context.MODE_PRIVATE),
        { BootCount.read(context.applicationContext) },
    )

    /**
     * Which boot this is, as a pause deadline understands it.
     *
     * Two signals, because either alone is wrong. `elapsedRealtime` going backwards is a
     * reboot the phone cannot miss — except when the new reading is taken inside the first
     * seconds after the restart, when it can still be larger than the stored one. And the
     * platform's `BOOT_COUNT` names the boot exactly, but its settings provider can refuse
     * to answer. Either signal alone would leave a pause from an earlier boot deciding on
     * this one's monotonic clock; together they close both (R12-CR-09).
     */
    private fun bootEpoch(): Long {
        val elapsed = SystemClock.elapsedRealtime()
        val previous = prefs.getLong(KEY_LAST_ELAPSED, -1L)
        val counted = bootCount()
        val storedCount = prefs.getLong(KEY_BOOT_COUNT, BootCount.UNKNOWN)
        var boot = prefs.getLong(KEY_BOOT, 1L)
        val restarted = previous >= 0L && elapsed < previous
        val countedChanged = counted >= 0L && storedCount >= 0L && counted != storedCount
        if (restarted || countedChanged) boot += 1
        prefs
            .edit()
            .putLong(KEY_LAST_ELAPSED, elapsed)
            .putLong(KEY_BOOT, boot)
            .putLong(KEY_BOOT_COUNT, counted)
            .apply()
        return boot
    }

    /**
     * A clock anchored at the moment the phone was enrolled, not at each read:
     * re-anchoring on every check would make every clock jump look legitimate.
     */
    fun clock(): TrustedClock {
        val boot = bootEpoch()
        val anchorE = prefs.getLong(KEY_ANCHOR_ELAPSED, -1L)
        val anchorW = prefs.getLong(KEY_ANCHOR_WALL, -1L)
        if (anchorE < 0L || anchorW < 0L) {
            val elapsed = SystemClock.elapsedRealtime()
            val wall = System.currentTimeMillis()
            prefs
                .edit()
                .putLong(KEY_ANCHOR_ELAPSED, elapsed)
                .putLong(KEY_ANCHOR_WALL, wall)
                .putLong(KEY_ANCHOR_BOOT, boot)
                .apply()
            return TrustedClock(
                elapsed = { SystemClock.elapsedRealtime() },
                wall = { System.currentTimeMillis() },
                boot = { prefs.getLong(KEY_BOOT, boot) },
                anchorElapsed = elapsed,
                anchorWall = wall,
                anchorBoot = boot,
            )
        }
        return TrustedClock(
            elapsed = { SystemClock.elapsedRealtime() },
            wall = { System.currentTimeMillis() },
            boot = { prefs.getLong(KEY_BOOT, boot) },
            anchorElapsed = anchorE,
            anchorWall = anchorW,
            anchorBoot = prefs.getLong(KEY_ANCHOR_BOOT, -1L),
        )
    }

    private fun deadline(): PauseDeadline? {
        val untilWall = prefs.getLong(KEY_UNTIL, 0L)
        if (untilWall <= 0L) return null
        return PauseDeadline(
            untilWall = untilWall,
            untilElapsed = prefs.getLong(KEY_UNTIL_ELAPSED, 0L),
            boot = prefs.getLong(KEY_BOOT_WHEN_PAUSED, -1L),
        )
    }

    fun isPaused(clock: TrustedClock = clock()): Boolean = activeDeadline(clock) != null

    /**
     * The pause that is in force right now, or null.
     *
     * The deadline is what the screen needs: [pausedUntil] returns the stored instant even
     * after it has passed, so a block launched in the second a pause lapses would name an
     * hour already gone. Asking for the active deadline keeps "is it paused?" and "until
     * when?" the same computation.
     */
    fun activeDeadline(clock: TrustedClock = clock()): PauseDeadline? = deadline()?.takeIf { it.active(clock) }

    fun pausedUntil(): Long = prefs.getLong(KEY_UNTIL, 0L)

    fun pauseUntil(epochMillis: Long) {
        val clock = clock()
        val remaining = (epochMillis - System.currentTimeMillis()).coerceAtLeast(0L)
        prefs
            .edit()
            .putLong(KEY_UNTIL, epochMillis)
            .putLong(KEY_UNTIL_ELAPSED, SystemClock.elapsedRealtime() + remaining)
            .putLong(KEY_BOOT_WHEN_PAUSED, prefs.getLong(KEY_BOOT, 1L))
            .apply()
    }

    fun resume() {
        prefs
            .edit()
            .remove(KEY_UNTIL)
            .remove(KEY_UNTIL_ELAPSED)
            .apply()
    }

    /**
     * Forgets any pause left by a previous enrollment.
     *
     * Called when this phone is paired again: a pause is a fact about one family, and
     * carrying it into a new one would keep a stranger's app blocked on the child's phone.
     *
     * Only the pause keys go. The boot counter and the trusted-clock anchor are device
     * state, not family state — clearing them here would hand a re-pair the power to
     * reset the anti-tamper anchor, and a child cannot re-pair without a parent's code
     * anyway.
     */
    fun clear() {
        prefs
            .edit()
            .remove(KEY_UNTIL)
            .remove(KEY_UNTIL_ELAPSED)
            .remove(KEY_BOOT_WHEN_PAUSED)
            .apply()
    }

    private companion object {
        const val KEY_UNTIL = "paused_until"
        const val KEY_UNTIL_ELAPSED = "paused_until_elapsed"
        const val KEY_BOOT_WHEN_PAUSED = "paused_boot"
        const val KEY_LAST_ELAPSED = "last_elapsed"
        const val KEY_BOOT = "boot"
        const val KEY_BOOT_COUNT = "boot_count"
        const val KEY_ANCHOR_ELAPSED = "anchor_elapsed"
        const val KEY_ANCHOR_WALL = "anchor_wall"
        const val KEY_ANCHOR_BOOT = "anchor_boot"
    }
}
