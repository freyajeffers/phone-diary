package com.jeffers.phonediary.guard

import android.content.Context
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.FocusReleaseStore
import com.jeffers.phonediary.security.BreakGlass

/**
 * The actions an accepted offline code may perform, and nothing else.
 *
 * `unenroll` is deliberately absent: it removes the phone's management entirely, it is
 * owner-only on the server, and the portal already has a typed confirmation for it. A code
 * that could un-manage a phone from the block screen would be the most dangerous thing this
 * feature could invent — and the block screen is the surface a child holds.
 */
interface BreakGlassActions {
    /**
     * Pauses the phone's locked Private DNS for [minutes].
     *
     * The scope is called `dns_pause_15m`, and it used to pause *apps* — the guard's
     * `PauseStore`, which blocks the child in more apps from the one screen she is already
     * blocked on. It did nothing she could observe and nothing the name promised
     * (R12-A8-07). The name is kept: the subkey's info string is what the server and the
     * phone must agree on byte for byte, so renaming it would invalidate every code a parent
     * has written down.
     */
    fun pausePrivateDns(minutes: Int): Boolean

    fun addBonus(
        packageName: String,
        minutes: Int,
    )

    fun release(packageName: String)
}

/** What one redemption did, for the sentence the child reads and the record left behind. */
enum class BreakGlassOutcome {
    /** The action happened. */
    APPLIED,

    /**
     * A real code for a scope this screen will not perform.
     *
     * The digits verified, so the parent did nothing wrong; the scope is the portal's.
     */
    PORTAL_ONLY,

    /** The code verified and the phone could not perform it. */
    UNAVAILABLE,
}

/**
 * The one place a scope name becomes an effect.
 *
 * The code's digits already told the phone which scope it was minted for; this maps that
 * name onto the guard's own vocabulary and says what happened. The three outcomes exist
 * because "it did not work" is three different things to the person typing: a scope this
 * screen never performs, a phone that could not perform it, and an unknown name (which is
 * reported as [BreakGlassOutcome.UNAVAILABLE] and should be unreachable — the verification
 * step only accepts known scopes).
 */
class BreakGlassRedeemer(
    private val actions: BreakGlassActions,
    /** Where a redemption is recorded; the device path writes the capture log. */
    private val record: (scope: String, detail: String) -> Unit = { _, _ -> },
) {
    /** Applies [scope], and says what it did. */
    fun apply(
        scope: String,
        packageName: String,
    ): BreakGlassOutcome =
        when (scope) {
            "bonus_30m" -> {
                actions.addBonus(packageName, 30)
                record(scope, "bonus_30m $packageName")
                BreakGlassOutcome.APPLIED
            }
            "dns_pause_15m" -> pauseDns(scope)
            "exit_focus" -> {
                actions.release(packageName)
                record(scope, "exit_focus $packageName")
                BreakGlassOutcome.APPLIED
            }
            BreakGlass.UNENROLL_SCOPE -> {
                // Named, not fallen through to. The phone recognises the code so it can say
                // where it belongs instead of calling an owner's code a typo, and the portal
                // is the only surface that performs it (R12-A8-07).
                record(scope, "refused: portal only")
                BreakGlassOutcome.PORTAL_ONLY
            }
            else -> {
                record(scope, "refused: unknown scope")
                BreakGlassOutcome.UNAVAILABLE
            }
        }

    private fun pauseDns(scope: String): BreakGlassOutcome {
        val opened = runCatching { actions.pausePrivateDns(15) }.getOrDefault(false)
        record(scope, if (opened) "dns_pause_15m" else "refused: no device owner")
        return if (opened) BreakGlassOutcome.APPLIED else BreakGlassOutcome.UNAVAILABLE
    }
}

/** The guard's real stores, behind the interface the redeemer is tested against. */
class DeviceBreakGlassActions(
    private val context: Context,
) : BreakGlassActions {
    override fun pausePrivateDns(minutes: Int): Boolean = DnsPause.pauseFor(minutes)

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

/** Records one redemption where the rest of the phone's receipts go. */
internal fun breakGlassRecorder(context: Context): (String, String) -> Unit {
    val log = CaptureLog.forContext(context)
    return { scope, detail -> runCatching { log.record("BREAKGLASS_REDEEMED", "$scope: $detail") } }
}
