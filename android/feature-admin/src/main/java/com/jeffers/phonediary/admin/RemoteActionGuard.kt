package com.jeffers.phonediary.admin

/**
 * The rules a parent's remote lock and remote wipe obey, as pure state transitions.
 *
 * These are the two commands that can take a phone away from the child using it, so the rules
 * matter more than the plumbing (R9-CR-03, R10-ADV8-04):
 *
 * - a lock is rate-limited (one per 15 minutes, four a day) and refuses to fire during a call,
 *   because a phone that can be locked mid-emergency-call is a phone a parent can weaponise;
 * - a wipe is never immediate. It runs a **24-hour countdown** the child can cancel with the
 *   phone's own lockscreen authentication, because the person holding the phone is the one who
 *   knows whether they are in danger;
 * - a wipe is hard-blocked for **72 hours after `EMERGENCY_STOP_COLLECTION`**, because the
 *   moment a parent stops collection is exactly the moment retaliation would destroy the local
 *   evidence of whatever prompted the stop.
 *
 * All of it is arithmetic on injectable times so the tests are the specification.
 */
data class RemoteLockState(
    val lastLockMs: Long = 0L,
    val windowStartMs: Long = 0L,
    val dayCount: Int = 0,
    val consumed: Set<String> = emptySet(),
)

data class RemoteWipeState(
    val pendingCommandId: String? = null,
    val executeAtMs: Long = 0L,
    val blockedUntilMs: Long = 0L,
    val consumed: Set<String> = emptySet(),
    /**
     * The cancellation and execution bookkeeping. A countdown that is cancelled has no
     * pending command id any more, but the journal and the audit need to know *which* command
     * was voided and when; a wipe that has run must not be cancellable or re-runnable either.
     */
    val cancelledCommandId: String? = null,
    val cancelledAtMs: Long = 0L,
    val executedCommandId: String? = null,
    val executedAtMs: Long = 0L,
    /** When this pending window was scheduled; the journal's activation timestamp. */
    val scheduledAtMs: Long = 0L,
)

/**
 * An emergency stop as a window rather than a boolean: when it was activated by which command,
 * and when the 72 hours it buys expire. The wipe block is this window, checked against a clock,
 * so it expires on its own and a replayed stop command cannot extend it by arriving late.
 *
 * The collection gate is a separate control (collection stays stopped until a resume), which is
 * why this exists beside it: the wipe block is time-boxed, the gate is not.
 */
data class RemoteStopState(
    val commandId: String? = null,
    val activatedAtMs: Long = 0L,
    val expiresAtMs: Long = 0L,
    val consumed: Set<String> = emptySet(),
)

@Suppress("TooManyFunctions") // named transitions per rule, as the review checklist expects
object RemoteActionGuard {
    const val LOCK_COOLDOWN_MS: Long = 15L * 60L * 1000L
    const val LOCK_MAX_PER_DAY: Int = 4
    const val DAY_MS: Long = 24L * 60L * 60L * 1000L
    const val WIPE_COUNTDOWN_MS: Long = 24L * 60L * 60L * 1000L
    const val STOP_BLOCK_MS: Long = 72L * 60L * 60L * 1000L

    /**
     * The stop window: from activation until activation + 72h, inclusive of neither endpoint's
     * expiry. [stopActivated] is the only question the wipe block asks, so the hold cannot be
     * extended by a replayed or late stop command ([stopApplied] refuses a consumed id).
     */
    fun stopActivated(
        stop: RemoteStopState,
        nowMs: Long,
    ): Boolean = stop.activatedAtMs > 0L && nowMs < stop.expiresAtMs

    fun stopExpired(
        stop: RemoteStopState,
        nowMs: Long,
    ): Boolean = !stopActivated(stop, nowMs)

    /** True while the 72h wipe block is live; the single clock check the wipe path uses. */
    fun stopHoldsWipe(
        stop: RemoteStopState,
        nowMs: Long,
    ): Boolean = stopActivated(stop, nowMs)

    /**
     * Records a stop activation. A command id that has already activated a stop is a replay and
     * returns the state untouched — a stale stop arriving after the 72h window must not reopen
     * the block, and a duplicate delivery must not move the expiry.
     */
    fun stopApplied(
        stop: RemoteStopState,
        commandId: String,
        nowMs: Long,
    ): RemoteStopState {
        if (commandId in stop.consumed) return stop
        return stop.copy(
            commandId = commandId,
            activatedAtMs = nowMs,
            expiresAtMs = nowMs + STOP_BLOCK_MS,
            consumed = remember(stop.consumed, commandId),
        )
    }

    const val REASON_NOT_DEVICE_OWNER: String = "not_device_owner"
    const val REASON_SIGNATURE_REQUIRED: String = "dual_signature_required"
    const val REASON_EMERGENCY_STOP: String = "blocked_by_emergency_stop"
    const val REASON_IN_CALL: String = "blocked_during_active_call"
    const val REASON_COOLDOWN: String = "force_lock_cooldown_active"
    const val REASON_DAILY_CAP: String = "force_lock_daily_cap_reached"
    const val REASON_CONSUMED: String = "command_already_consumed"
    const val REASON_EXPIRED: String = "command_expired"
    const val REASON_WIPE_BLOCKED_72H: String = "wipe_blocked_by_emergency_stop_72h"
    const val REASON_REKOR: String = "invalid_or_missing_rekor_proof"
    const val REASON_NO_PENDING_WIPE: String = "no_pending_wipe"
    const val REASON_COUNTDOWN_ACTIVE: String = "countdown_still_active"
    const val REASON_ALREADY_EXECUTED: String = "wipe_already_executed"

    private const val MAX_CONSUMED = 50

    @Suppress("ReturnCount", "LongParameterList") // one named refusal per rule; the caller passes the facts
    fun lockRefusal(
        state: RemoteLockState,
        commandId: String,
        nowMs: Long,
        isOwner: Boolean,
        dualSignatureVerified: Boolean,
        emergencyStopped: Boolean,
        inCall: Boolean,
    ): String? {
        if (!isOwner) return REASON_NOT_DEVICE_OWNER
        if (!dualSignatureVerified) return REASON_SIGNATURE_REQUIRED
        if (emergencyStopped) return REASON_EMERGENCY_STOP
        if (inCall) return REASON_IN_CALL
        if (commandId in state.consumed) return REASON_CONSUMED
        if (nowMs - state.lastLockMs < LOCK_COOLDOWN_MS) return REASON_COOLDOWN
        val dayCount = if (nowMs - state.windowStartMs >= DAY_MS) 0 else state.dayCount
        if (dayCount >= LOCK_MAX_PER_DAY) return REASON_DAILY_CAP
        return null
    }

    fun lockApplied(
        state: RemoteLockState,
        commandId: String,
        nowMs: Long,
    ): RemoteLockState {
        val dayCount = if (nowMs - state.windowStartMs >= DAY_MS) 0 else state.dayCount
        return RemoteLockState(
            lastLockMs = nowMs,
            windowStartMs = if (dayCount == 0) nowMs else state.windowStartMs,
            dayCount = dayCount + 1,
            consumed = remember(state.consumed, commandId),
        )
    }

    @Suppress("ReturnCount", "LongParameterList") // one named refusal per rule; the caller passes the facts
    fun wipeRefusal(
        state: RemoteWipeState,
        commandId: String,
        expiresAtSeconds: Long,
        nowMs: Long,
        isOwner: Boolean,
        dualSignatureVerified: Boolean,
        emergencyStopped: Boolean,
        rekorRefusal: String?,
    ): String? {
        if (!isOwner) return REASON_NOT_DEVICE_OWNER
        if (!dualSignatureVerified) return REASON_SIGNATURE_REQUIRED
        if (emergencyStopped || nowMs < state.blockedUntilMs) return REASON_WIPE_BLOCKED_72H
        if (nowMs / 1000L > expiresAtSeconds) return REASON_EXPIRED
        if (commandId in state.consumed) return REASON_CONSUMED
        if (rekorRefusal != null) return "$REASON_REKOR:$rekorRefusal"
        return null
    }

    /** A scheduled wipe keeps the earliest deadline: a second command cannot shorten it. */
    fun wipeScheduled(
        state: RemoteWipeState,
        commandId: String,
        nowMs: Long,
    ): RemoteWipeState {
        val active =
            state.pendingCommandId != null &&
                state.cancelledCommandId == null &&
                state.executedCommandId == null
        return RemoteWipeState(
            pendingCommandId = if (active) state.pendingCommandId else commandId,
            executeAtMs =
                if (active && state.executeAtMs > 0L) {
                    state.executeAtMs
                } else {
                    nowMs + WIPE_COUNTDOWN_MS
                },
            blockedUntilMs = state.blockedUntilMs,
            consumed = remember(state.consumed, commandId),
            cancelledCommandId = state.cancelledCommandId,
            cancelledAtMs = state.cancelledAtMs,
            executedCommandId = state.executedCommandId,
            executedAtMs = state.executedAtMs,
            scheduledAtMs = if (active && state.scheduledAtMs > 0L) state.scheduledAtMs else nowMs,
        )
    }

    /**
     * Voides a countdown that has not lapsed. The command id and the time are kept so the journal
     * can say which wipe was cancelled and when; the pending id is cleared so the worker cannot
     * fire it later.
     */
    fun wipeCancelledLocally(
        state: RemoteWipeState,
        cancelledCommandId: String? = null,
        cancelledAtMs: Long = 0L,
    ): RemoteWipeState {
        val cancelled = state.copy(pendingCommandId = null, executeAtMs = 0L)
        return cancelled.copy(
            cancelledCommandId = cancelledCommandId ?: state.cancelledCommandId,
            cancelledAtMs = if (cancelledAtMs > 0L) cancelledAtMs else state.cancelledAtMs,
        )
    }

    /** An emergency stop both blocks the next 72 hours and cancels anything counting down. */
    fun emergencyStopped(
        state: RemoteWipeState,
        nowMs: Long,
    ): RemoteWipeState =
        state.copy(
            pendingCommandId = null,
            executeAtMs = 0L,
            blockedUntilMs = nowMs + STOP_BLOCK_MS,
        )

    fun wipeDue(
        state: RemoteWipeState,
        nowMs: Long,
    ): Boolean =
        state.pendingCommandId != null &&
            state.executeAtMs in 1..nowMs &&
            state.cancelledCommandId == null &&
            state.executedCommandId == null

    fun wipeBlocked(
        state: RemoteWipeState,
        nowMs: Long,
    ): Boolean = nowMs < state.blockedUntilMs

    /**
     * The one ordering the execution path must keep, as a pure decision so it can be tested
     * without a device: the 72h stop window is checked first (a wipe due inside a stop must not
     * fire), then an already-executed or cancelled command, then the deadline. A wipe that is
     * due, uncancelled and outside every stop window returns null and proceeds.
     */
    fun wipeExecutionRefusal(
        state: RemoteWipeState,
        stop: RemoteStopState,
        nowMs: Long,
    ): String? {
        if (stopHoldsWipe(stop, nowMs)) return REASON_WIPE_BLOCKED_72H
        if (state.executedCommandId != null) return REASON_ALREADY_EXECUTED
        if (state.cancelledCommandId != null) return REASON_NO_PENDING_WIPE
        if (!wipeDue(state, nowMs)) return REASON_COUNTDOWN_ACTIVE
        return null
    }

    private fun remember(
        consumed: Set<String>,
        commandId: String,
    ): Set<String> = (consumed + commandId).toList().takeLast(MAX_CONSUMED).toSet()
}
