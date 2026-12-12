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
)

object RemoteActionGuard {
    const val LOCK_COOLDOWN_MS: Long = 15L * 60L * 1000L
    const val LOCK_MAX_PER_DAY: Int = 4
    const val DAY_MS: Long = 24L * 60L * 60L * 1000L
    const val WIPE_COUNTDOWN_MS: Long = 24L * 60L * 60L * 1000L
    const val STOP_BLOCK_MS: Long = 72L * 60L * 60L * 1000L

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
    ): RemoteWipeState =
        RemoteWipeState(
            pendingCommandId = state.pendingCommandId ?: commandId,
            executeAtMs = state.executeAtMs.takeIf { it > 0L } ?: (nowMs + WIPE_COUNTDOWN_MS),
            blockedUntilMs = state.blockedUntilMs,
            consumed = remember(state.consumed, commandId),
        )

    fun wipeCancelledLocally(state: RemoteWipeState): RemoteWipeState {
        val cancelled = state.copy(pendingCommandId = null, executeAtMs = 0L)
        return cancelled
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
    ): Boolean = state.pendingCommandId != null && state.executeAtMs in 1..nowMs

    fun wipeBlocked(
        state: RemoteWipeState,
        nowMs: Long,
    ): Boolean = nowMs < state.blockedUntilMs

    private fun remember(
        consumed: Set<String>,
        commandId: String,
    ): Set<String> = (consumed + commandId).toList().takeLast(MAX_CONSUMED).toSet()
}
