package com.jeffers.phonediary.guard

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import com.jeffers.phonediary.security.BootCount
import com.jeffers.phonediary.security.BootIdentity
import com.jeffers.phonediary.security.TrustedClock
import com.jeffers.phonediary.security.TrustedClockStore
import com.jeffers.phonediary.security.TrustedTimeAnchor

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
     * Which boot this is, from this phone's own durable record ([BootCount]).
     *
     * Injected for the same reason the clock is: a store's rule about boots has to be testable
     * without a device, and a JVM test has no `Settings.Global` and no Keystore.
     */
    private val bootIdentity: () -> BootIdentity = { BootIdentity(BootCount.UNKNOWN, 0L, BootCount.UNKNOWN) },
    /**
     * The server-anchored trusted time, when this phone has one ([TrustedClockStore]).
     *
     * Injected as a value rather than a `Context` so the JVM tests can hand it
     * [TrustedTimeAnchor.EMPTY] and keep every Keystore call out of the unit suite.
     */
    private val trustedAnchor: () -> TrustedTimeAnchor = { TrustedTimeAnchor.EMPTY },
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences("pause_state", Context.MODE_PRIVATE),
        { BootCount.current(context.applicationContext) },
        { TrustedClockStore(context.applicationContext).anchor() },
    )

    /**
     * Which boot this is, as a pause deadline understands it.
     *
     * [BootCount] already answers this durably: its count moves once per boot from the platform
     * count or a restarted monotonic reading, survives the process, and reports tampering instead
     * of believing an edited record. This store used to infer the same thing from two preference
     * keys of its own, which meant two answers to one question — and its answer was the one a
     * cleared preferences file could reset.
     *
     * A tampered identity is deliberately still a number: it is the *boot's* name, and a pause
     * filed under a forged one is refused by the trusted clock, not by silently matching.
     */
    private fun bootEpoch(): Long = bootIdentity().count

    /**
     * The clock the pause and the day plan are measured against.
     *
     * When the server has anchored this phone ([trustedAnchor]), that anchor is used and is the
     * only one that can make the clock [TrustedClock.Trust.ANCHORED]. Otherwise the store falls
     * back to the anchor it made at enrolment, which is this phone's own reading: it still detects
     * a clock that moves during this boot, and it never claims to be trusted.
     */
    fun clock(): TrustedClock {
        val trusted = trustedAnchor()
        if (trusted.isPresent) {
            return trusted.clock(
                elapsed = { SystemClock.elapsedRealtime() },
                wall = { System.currentTimeMillis() },
                boot = ::bootEpoch,
            )
        }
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
            return clockOver(
                TrustedClock.Anchor(trustedWall = wall, localWall = wall, elapsed = elapsed, boot = boot),
                wall,
            )
        }
        return clockOver(
            TrustedClock.Anchor(
                trustedWall = anchorW,
                localWall = anchorW,
                elapsed = anchorE,
                boot = prefs.getLong(KEY_ANCHOR_BOOT, -1L),
            ),
            anchorW,
        )
    }

    private fun clockOver(
        anchor: TrustedClock.Anchor,
        anchorWall: Long,
    ): TrustedClock =
        TrustedClock(
            elapsed = { SystemClock.elapsedRealtime() },
            wall = { System.currentTimeMillis() },
            boot = ::bootEpoch,
            anchor = anchor,
            // The wall instant this store saw when it made the anchor is the most it can vouch
            // for: a later wall reading below it is a rollback even on a phone that never synced.
            trustedWallFloor = anchorWall.takeIf { it > 0L },
        )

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

    /**
     * Starts a pause until [epochMillis].
     *
     * The elapsed deadline is measured from [nowWallMillis] rather than from the wall clock, so the
     * caller decides what "now" is: a pause set by a parent's command is timed against the same
     * trusted clock the command was clamped with, and a phone whose clock is wrong cannot make the
     * pause longer or shorter by being wrong.
     */
    fun pauseUntil(
        epochMillis: Long,
        nowWallMillis: Long = System.currentTimeMillis(),
    ) {
        val remaining = (epochMillis - nowWallMillis).coerceAtLeast(0L)
        prefs
            .edit()
            .putLong(KEY_UNTIL, epochMillis)
            .putLong(KEY_UNTIL_ELAPSED, SystemClock.elapsedRealtime() + remaining)
            .putLong(KEY_BOOT_WHEN_PAUSED, bootEpoch())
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
     * Only the pause keys go. The boot identity ([BootCount]) and the trusted-clock anchor are
     * device state, not family state — clearing them here would hand a re-pair the power to reset
     * the anti-tamper anchor, and a child cannot re-pair without a parent's code anyway.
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
        const val KEY_ANCHOR_ELAPSED = "anchor_elapsed"
        const val KEY_ANCHOR_WALL = "anchor_wall"
        const val KEY_ANCHOR_BOOT = "anchor_boot"
    }
}
