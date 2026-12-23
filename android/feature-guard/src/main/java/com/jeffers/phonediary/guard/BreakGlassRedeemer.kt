package com.jeffers.phonediary.guard

import android.content.Context
import android.os.SystemClock
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.FocusReleaseStore
import com.jeffers.phonediary.security.BootCount
import com.jeffers.phonediary.security.BreakGlass
import com.jeffers.phonediary.security.BreakGlassState
import com.jeffers.phonediary.security.BreakGlassVerdict
import com.jeffers.phonediary.security.DnsPauseStore
import com.jeffers.phonediary.security.DnsPauseWindow

/**
 * The actions an accepted offline code may perform, and nothing else.
 *
 * This interface is the *only* way a scope becomes an effect, and it is reachable only from
 * [BreakGlassRedeemer], which is reachable only from a caller holding a
 * [BreakGlassVerdict.Accepted] for a known scope. There is deliberately no entry point that
 * takes a scope name and no code: an unknown command is refused by name, and a known one
 * cannot be reached without the digits that minted it.
 *
 * `unenroll` is deliberately not performed here: it removes the phone's management entirely,
 * it is owner-only on the server, and the portal already has a typed confirmation for it. A
 * code that could un-manage a phone from the block screen would be the most dangerous thing
 * this feature could invent — and the block screen is the surface a child holds.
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
 *
 * @param verify the last gate before any effect. It is a function of the *typed digits*,
 *   not of the scope, and it answers with the verdict the phone already computed: the
 *   redeemer refuses anything that is not [BreakGlassVerdict.Accepted] for exactly the scope
 *   being applied. The default is a refusal, so a caller that forgets it gets nothing rather
 *   than everything.
 */
class BreakGlassRedeemer(
    private val actions: BreakGlassActions,
    /** Where a redemption is recorded; the device path writes the capture log. */
    private val record: (scope: String, detail: String) -> Unit = { _, _ -> },
    /** The verdict for the typed digits, or a refusal. See the class note. */
    private val verify: (typed: String) -> BreakGlassVerdict = { BreakGlassVerdict.WrongCode(BreakGlassState()) },
) {
    /**
     * Applies [scope], and says what it did.
     *
     * [packageName] is context for the two app-scoped commands and is ignored by the rest;
     * it is bounded before it reaches a store or a receipt, because it comes from a screen.
     */
    fun apply(
        typed: String,
        scope: String,
        packageName: String,
    ): BreakGlassOutcome {
        val verdict = runCatching { verify(typed) }.getOrNull()
        val accepted = verdict as? BreakGlassVerdict.Accepted
        if (accepted == null || accepted.scope != scope) {
            // Not authenticated, or a code that really belongs to a different action: the
            // name and the digits have to agree, or one code would do another's work.
            record(scope.take(MAX_SCOPE), "refused: no accepted code")
            return BreakGlassOutcome.UNAVAILABLE
        }
        if (scope !in BreakGlass.SCOPES) {
            record(scope.take(MAX_SCOPE), "refused: unknown scope")
            return BreakGlassOutcome.UNAVAILABLE
        }
        val bounded = packageName.take(MAX_PACKAGE)
        return when (scope) {
            "bonus_30m" ->
                performed(scope, "bonus_30m $bounded") { actions.addBonus(bounded, 30) }
            "dns_pause_15m" -> pauseDns(scope)
            "exit_focus" ->
                performed(scope, "exit_focus $bounded") { actions.release(bounded) }
            BreakGlass.UNENROLL_SCOPE -> {
                // Named, not fallen through to. The phone recognises the code so it can say
                // where it belongs instead of calling an owner's code a typo, and the portal
                // is the only surface that performs it (R12-A8-07).
                record(scope, "refused: portal only")
                BreakGlassOutcome.PORTAL_ONLY
            }
            else -> {
                // Unreachable by construction: the accepted verdict named this scope and
                // the set above is the same one verification iterates. Refused, not assumed.
                record(scope.take(MAX_SCOPE), "refused: unknown scope")
                BreakGlassOutcome.UNAVAILABLE
            }
        }
    }

    /**
     * The one scope whose effect is a window rather than a single write.
     *
     * The window is recorded first, synchronously, and the DNS release is applied only when
     * it landed: a release with no record of when it ends is exactly the state nobody can
     * recover from. A phone that cannot open its DNS still leaves the record, and the
     * restore worker puts the host back at the deadline.
     */
    private fun pauseDns(scope: String): BreakGlassOutcome {
        val minutes = (DnsPauseWindow.BREAK_GLASS_MS / 60_000L).toInt()
        val opened = runCatching { actions.pausePrivateDns(minutes) }.getOrDefault(false)
        record(scope, if (opened) "${DnsPauseWindow.SCOPE} ${minutes}m" else "refused: no device owner")
        return if (opened) BreakGlassOutcome.APPLIED else BreakGlassOutcome.UNAVAILABLE
    }

    /** Runs one action, keeps the receipt honest about whether it threw, and says so. */
    private fun performed(
        scope: String,
        detail: String,
        action: () -> Unit,
    ): BreakGlassOutcome {
        val failed = runCatching(action).isFailure
        record(scope, if (failed) "$detail (failed)" else detail)
        return if (failed) BreakGlassOutcome.UNAVAILABLE else BreakGlassOutcome.APPLIED
    }

    private companion object {
        /** A package name Android accepts is 255 bytes; a receipt is not a place for more. */
        const val MAX_PACKAGE = 255

        /** Scope names are a fixed vocabulary; a stored receipt never needs more. */
        const val MAX_SCOPE = 32
    }
}

/** The guard's real stores, behind the interface the redeemer is tested against. */
class DeviceBreakGlassActions(
    private val context: Context,
) : BreakGlassActions {
    /**
     * Opens the DNS and records the window in the same call, in that order of importance.
     *
     * The window is what makes the pause end: it is written before the release is asked
     * for and kept even when the release is refused, so a phone that could not open its
     * DNS still has a record that a code was spent and a worker that will put the host
     * back. The release is the Device Owner write; the window is the deadline the whole
     * feature rests on (R12-A8-07).
     */
    override fun pausePrivateDns(minutes: Int): Boolean {
        val now = SystemClock.elapsedRealtime()
        val boot = BootCount.read(context)
        val window =
            DnsPauseWindow(
                startedElapsedMs = now,
                budgetMs = minutes.toLong().coerceIn(1L, DnsPauseWindow.BREAK_GLASS_MS / 60_000L) * 60_000L,
                bootCount = boot,
            )
        if (!DnsPauseStore(context).save(window, now, boot)) return false
        return DnsPause.pauseFor(minutes)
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

/**
 * The verdict a typed code earns on this phone, read once so the redeemer can be handed it.
 *
 * Kept beside [BreakGlassRedeemer] rather than inside the screen so there is one sentence
 * about where a code is verified: [BreakGlass.verify], against the stored seed and the stored
 * replay ledger. The returned verdict is what the redeemer checks again before any effect.
 */
fun breakGlassVerdict(
    typed: String,
    seed: ByteArray,
    deviceId: String,
    state: BreakGlassState,
    wallMillis: Long,
    nowElapsedMillis: Long,
    nowBootCount: Long,
): BreakGlassVerdict =
    BreakGlass.verify(
        typed = typed,
        seed = seed,
        deviceId = deviceId,
        scopes = BreakGlass.ATTEMPTED_SCOPES,
        state = state,
        wallMillis = wallMillis,
        nowElapsedMillis = nowElapsedMillis,
        nowBootCount = nowBootCount,
    )

/** Records one redemption where the rest of the phone's receipts go. */
internal fun breakGlassRecorder(context: Context): (String, String) -> Unit {
    val log = CaptureLog.forContext(context)
    return { scope, detail -> runCatching { log.record("BREAKGLASS_REDEEMED", "$scope: $detail") } }
}
