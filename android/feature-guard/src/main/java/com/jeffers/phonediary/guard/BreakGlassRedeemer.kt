package com.jeffers.phonediary.guard

import android.content.Context
import com.jeffers.phonediary.data.FocusReleaseStore

/**
 * The three things an accepted offline code may do, and nothing else.
 *
 * `unenroll` is deliberately absent: it removes the phone's management entirely, it is
 * owner-only on the server, and the portal already has a typed confirmation for it. A code
 * that could un-manage a phone from the block screen would be the most dangerous thing
 * this feature could invent.
 */
interface BreakGlassActions {
    fun pauseManagedApps(minutes: Int)

    fun addBonus(
        packageName: String,
        minutes: Int,
    )

    fun release(packageName: String)
}

/**
 * The one place a scope name becomes an effect.
 *
 * The code's digits already told the phone which scope it was minted for; this maps that
 * name onto the guard's own vocabulary. `dns_pause_15m` is the plan's name for a pause —
 * this app pauses managed apps rather than manipulating DNS, and the name is kept because
 * the subkey's info string is what the server and the phone must agree on byte for byte.
 */
class BreakGlassRedeemer(
    private val actions: BreakGlassActions,
) {
    /** Applies [scope]; false means the scope is not redeemable on a phone at all. */
    fun apply(
        scope: String,
        packageName: String,
    ): Boolean =
        when (scope) {
            "bonus_30m" -> {
                actions.addBonus(packageName, 30)
                true
            }
            "dns_pause_15m" -> {
                actions.pauseManagedApps(15)
                true
            }
            "exit_focus" -> {
                actions.release(packageName)
                true
            }
            else -> false
        }
}

/** The guard's real stores, behind the interface the redeemer is tested against. */
class DeviceBreakGlassActions(
    private val context: Context,
) : BreakGlassActions {
    override fun pauseManagedApps(minutes: Int) {
        PauseStore(context).pauseUntil(System.currentTimeMillis() + minutes * 60_000L)
    }

    override fun addBonus(
        packageName: String,
        minutes: Int,
    ) {
        if (packageName.isBlank()) return
        // The same arithmetic a parent's "yes" uses: a grant is worth its full minutes even
        // when the day's budget is already spent, so the floor travels with it.
        BonusStore(context).addGrant(packageName, minutes, UsageLedger(context).secondsToday(packageName))
    }

    /**
     * `exit_focus` means "leave focus", not "unblock one app".
     *
     * The old body unsuspended the app named on the block screen and nothing else, so an
     * `exit_focus` code handed to a phone in Lock Task changed nothing a child could see:
     * she was still pinned to the screen she had been pinned to before (R12-A1-07). Two
     * writes are what the scope actually asks for — the app comes back, and the focus
     * decision is released for a bounded window.
     */
    override fun release(packageName: String) {
        // The trusted clock, not the wall clock: a release is a parent's "not now", and a
        // phone whose clock has been moved must not be able to stretch it.
        FocusReleaseStore(context).release(PauseStore(context).clock().nowMillis())
        if (packageName.isNotBlank()) DeviceOwner.unsuspend(context, setOf(packageName))
    }
}
