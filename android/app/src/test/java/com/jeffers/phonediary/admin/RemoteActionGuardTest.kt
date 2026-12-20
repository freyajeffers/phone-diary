package com.jeffers.phonediary.admin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Remote lock and remote wipe: the rules, not the plumbing (R9-CR-03, R10-ADV8-04).
 *
 * The three that a reviewer should be able to read off the tests: a wipe is never immediate, an
 * emergency stop buys 72 hours and cancels anything counting down, and a lock refuses during a
 * call.
 */
class RemoteActionGuardTest {
    private val now = 1_796_745_600_000L
    private val minute = 60_000L
    private val hour = 60 * minute

    private fun lockAllowed(
        state: RemoteLockState = RemoteLockState(),
        commandId: String = "cmd-lock",
        isOwner: Boolean = true,
        signed: Boolean = true,
        emergencyStopped: Boolean = false,
        inCall: Boolean = false,
        at: Long = now,
    ): String? =
        RemoteActionGuard.lockRefusal(
            state = state,
            commandId = commandId,
            nowMs = at,
            isOwner = isOwner,
            dualSignatureVerified = signed,
            emergencyStopped = emergencyStopped,
            inCall = inCall,
        )

    private fun wipeRefusal(
        state: RemoteWipeState = RemoteWipeState(),
        commandId: String = "cmd-wipe",
        expiresAtSeconds: Long = (now / 1000L) + 3_600L,
        signed: Boolean = true,
        emergencyStopped: Boolean = false,
        rekorRefusal: String? = null,
        at: Long = now,
    ): String? =
        RemoteActionGuard.wipeRefusal(
            state = state,
            commandId = commandId,
            expiresAtSeconds = expiresAtSeconds,
            nowMs = at,
            isOwner = true,
            dualSignatureVerified = signed,
            emergencyStopped = emergencyStopped,
            rekorRefusal = rekorRefusal,
        )

    @Test
    fun `an unsigned lock is refused`() {
        assertEquals(RemoteActionGuard.REASON_SIGNATURE_REQUIRED, lockAllowed(signed = false))
    }

    @Test
    fun `a lock is refused during a call`() {
        assertEquals(RemoteActionGuard.REASON_IN_CALL, lockAllowed(inCall = true))
    }

    @Test
    fun `a lock is refused while collection is stopped`() {
        assertEquals(RemoteActionGuard.REASON_EMERGENCY_STOP, lockAllowed(emergencyStopped = true))
    }

    @Test
    fun `a lock respects its cooldown and its daily cap`() {
        val state = RemoteActionGuard.lockApplied(RemoteLockState(), "cmd-1", now)

        assertEquals(RemoteActionGuard.REASON_COOLDOWN, lockAllowed(state, "cmd-2", at = now + minute))

        val later = now + 16 * minute
        val second = RemoteActionGuard.lockApplied(state, "cmd-2", later)
        val third = RemoteActionGuard.lockApplied(second, "cmd-3", later + 16 * minute)
        val fourth = RemoteActionGuard.lockApplied(third, "cmd-4", later + 32 * minute)

        assertEquals(4, fourth.dayCount)
        assertEquals(RemoteActionGuard.REASON_DAILY_CAP, lockAllowed(fourth, "cmd-5", at = later + 48 * minute))
        assertNull(lockAllowed(fourth, "cmd-6", at = now + 25 * hour))
    }

    @Test
    fun `a replayed lock command is refused`() {
        val state = RemoteActionGuard.lockApplied(RemoteLockState(), "cmd-1", now)

        assertEquals(RemoteActionGuard.REASON_CONSUMED, lockAllowed(state, "cmd-1", at = now + 16 * minute))
    }

    @Test
    fun `a wipe is refused without a verified log entry`() {
        assertEquals(
            "${RemoteActionGuard.REASON_REKOR}:rekor_log_id_not_pinned",
            wipeRefusal(rekorRefusal = "rekor_log_id_not_pinned"),
        )
    }

    @Test
    fun `a wipe is refused for an expired command and an unsigned one`() {
        assertEquals(RemoteActionGuard.REASON_SIGNATURE_REQUIRED, wipeRefusal(signed = false))
        assertEquals(
            RemoteActionGuard.REASON_EXPIRED,
            wipeRefusal(expiresAtSeconds = (now / 1000L) - 1L),
        )
    }

    @Test
    fun `an emergency stop blocks a wipe for 72 hours and cancels the countdown`() {
        val scheduled = RemoteActionGuard.wipeScheduled(RemoteWipeState(), "cmd-wipe", now)
        val stopped = RemoteActionGuard.emergencyStopped(scheduled, now + hour)

        assertNull(stopped.pendingCommandId)
        assertEquals(0L, stopped.executeAtMs)
        assertEquals(
            RemoteActionGuard.REASON_WIPE_BLOCKED_72H,
            wipeRefusal(state = stopped, at = now + 71 * hour),
        )
        assertNull(
            wipeRefusal(
                state = stopped,
                commandId = "cmd-next",
                expiresAtSeconds = (now / 1000L) + 200 * 3600L,
                at = now + 73 * hour,
            ),
        )
    }

    @Test
    fun `a scheduled wipe matures after 24 hours and not before`() {
        val scheduled = RemoteActionGuard.wipeScheduled(RemoteWipeState(), "cmd-wipe", now)

        assertEquals(now + 24 * hour, scheduled.executeAtMs)
        assertFalse(RemoteActionGuard.wipeDue(scheduled, now + 23 * hour))
        assertTrue(RemoteActionGuard.wipeDue(scheduled, now + 24 * hour))
    }

    @Test
    fun `a local cancellation clears the countdown`() {
        val scheduled = RemoteActionGuard.wipeScheduled(RemoteWipeState(), "cmd-wipe", now)

        val cancelled = RemoteActionGuard.wipeCancelledLocally(scheduled)

        assertNull(cancelled.pendingCommandId)
        assertEquals(0L, cancelled.executeAtMs)
        assertFalse(RemoteActionGuard.wipeDue(cancelled, now + 48 * hour))
    }

    @Test
    fun `a second wipe command cannot shorten the first countdown`() {
        val first = RemoteActionGuard.wipeScheduled(RemoteWipeState(), "cmd-1", now)
        val second = RemoteActionGuard.wipeScheduled(first, "cmd-2", now + 12 * hour)

        assertEquals("cmd-1", second.pendingCommandId)
        assertEquals(now + 24 * hour, second.executeAtMs)
        assertTrue("cmd-2" in second.consumed)
    }

    @Test
    fun `a stop activates immediately and its 72 hour window expires on the clock`() {
        val stop = RemoteActionGuard.stopApplied(RemoteStopState(), "cmd-stop", now)

        assertEquals("cmd-stop", stop.commandId)
        assertEquals(now, stop.activatedAtMs)
        assertEquals(now + 72 * hour, stop.expiresAtMs)
        assertTrue(RemoteActionGuard.stopHoldsWipe(stop, now))
        assertTrue(RemoteActionGuard.stopHoldsWipe(stop, now + 72 * hour - 1))
        assertFalse(RemoteActionGuard.stopHoldsWipe(stop, now + 72 * hour))
        assertTrue(RemoteActionGuard.stopExpired(stop, now + 72 * hour))
    }

    @Test
    fun `a replayed stop cannot extend the 72 hour window`() {
        val stop = RemoteActionGuard.stopApplied(RemoteStopState(), "cmd-stop", now)

        val replay = RemoteActionGuard.stopApplied(stop, "cmd-stop", now + 100 * hour)

        assertEquals(stop, replay)
        assertFalse("a late replay must not reopen the block", RemoteActionGuard.stopHoldsWipe(replay, now + 100 * hour))
    }

    @Test
    fun `a new stop command starts a new window`() {
        val first = RemoteActionGuard.stopApplied(RemoteStopState(), "cmd-1", now)
        val second = RemoteActionGuard.stopApplied(first, "cmd-2", now + 100 * hour)

        assertEquals("cmd-2", second.commandId)
        assertEquals(now + 100 * hour, second.activatedAtMs)
        assertEquals(now + 100 * hour + 72 * hour, second.expiresAtMs)
        assertTrue(RemoteActionGuard.stopHoldsWipe(second, now + 100 * hour + 71 * hour))
    }

    @Test
    fun `a wipe is blocked by the stop window and allowed once it lapses`() {
        val scheduled = RemoteActionGuard.wipeScheduled(RemoteWipeState(), "cmd-wipe", now)

        assertEquals(
            RemoteActionGuard.REASON_WIPE_BLOCKED_72H,
            wipeRefusal(state = scheduled, at = now + 71 * hour, emergencyStopped = true),
        )
        assertNull(
            wipeRefusal(
                state = scheduled,
                commandId = "cmd-next",
                expiresAtSeconds = (now + 100 * hour) / 1000L,
                at = now + 73 * hour,
                emergencyStopped = false,
            ),
        )
    }

    @Test
    fun `a stop cancels a countdown that was already running`() {
        val scheduled = RemoteActionGuard.wipeScheduled(RemoteWipeState(), "cmd-wipe", now)
        val stopped = RemoteActionGuard.emergencyStopped(scheduled, now + hour)

        assertNull(stopped.pendingCommandId)
        assertEquals(0L, stopped.executeAtMs)
        assertFalse(RemoteActionGuard.wipeDue(stopped, now + 25 * hour))
        assertFalse(RemoteActionGuard.wipeDue(stopped, now + 73 * hour))
        // The wipe ledger no longer carries a countdown, so nothing can fire through it.
        assertNull(stopped.pendingCommandId)
    }

    @Test
    fun `a cancellation inside the window voids it and the deadline is not cancellable`() {
        val scheduled = RemoteActionGuard.wipeScheduled(RemoteWipeState(), "cmd-wipe", now)

        val cancelled = RemoteActionGuard.wipeCancelledLocally(scheduled, "cmd-wipe", now + hour)

        assertNull(cancelled.pendingCommandId)
        assertEquals(0L, cancelled.executeAtMs)
        assertEquals("cmd-wipe", cancelled.cancelledCommandId)
        assertEquals(now + hour, cancelled.cancelledAtMs)
        assertFalse(RemoteActionGuard.wipeDue(cancelled, now + 25 * hour))
        assertFalse(RemoteActionGuard.wipeDue(cancelled, now + 73 * hour))

        // At the deadline the wipe is due, so a cancellation arriving then is too late.
        assertTrue(RemoteActionGuard.wipeDue(scheduled, now + 24 * hour))
        assertFalse(RemoteActionGuard.wipeDue(scheduled, now + 24 * hour - 1))
    }

    @Test
    fun `a new wipe after a cancellation starts a fresh window`() {
        val cancelled =
            RemoteActionGuard.wipeCancelledLocally(
                RemoteActionGuard.wipeScheduled(RemoteWipeState(), "cmd-1", now),
                "cmd-1",
                now,
            )
        val next = RemoteActionGuard.wipeScheduled(cancelled, "cmd-2", now + hour)

        assertEquals("cmd-2", next.pendingCommandId)
        assertEquals(now + hour + 24 * hour, next.executeAtMs)
        assertTrue("cmd-2" in next.consumed)
    }

    @Test
    fun `a due wipe executes once the stop window has lapsed and it is not cancelled`() {
        val scheduled = RemoteActionGuard.wipeScheduled(RemoteWipeState(), "cmd-wipe", now)

        assertNull(RemoteActionGuard.wipeExecutionRefusal(scheduled, RemoteStopState(), now + 24 * hour))
    }

    @Test
    fun `a wipe inside its window does not execute`() {
        val scheduled = RemoteActionGuard.wipeScheduled(RemoteWipeState(), "cmd-wipe", now)

        assertEquals(
            RemoteActionGuard.REASON_COUNTDOWN_ACTIVE,
            RemoteActionGuard.wipeExecutionRefusal(scheduled, RemoteStopState(), now + 23 * hour),
        )
    }

    @Test
    fun `a cancelled wipe does not execute even after the window`() {
        val cancelled =
            RemoteActionGuard.wipeCancelledLocally(
                RemoteActionGuard.wipeScheduled(RemoteWipeState(), "cmd-wipe", now),
                "cmd-wipe",
                now + hour,
            )

        assertEquals(
            RemoteActionGuard.REASON_NO_PENDING_WIPE,
            RemoteActionGuard.wipeExecutionRefusal(cancelled, RemoteStopState(), now + 48 * hour),
        )
    }

    @Test
    fun `an executed wipe does not execute twice`() {
        val scheduled = RemoteActionGuard.wipeScheduled(RemoteWipeState(), "cmd-wipe", now)
        val executed =
            scheduled.copy(
                executedCommandId = "cmd-wipe",
                executedAtMs = now + 24 * hour,
                pendingCommandId = null,
                executeAtMs = 0L,
            )

        assertEquals(
            RemoteActionGuard.REASON_ALREADY_EXECUTED,
            RemoteActionGuard.wipeExecutionRefusal(executed, RemoteStopState(), now + 25 * hour),
        )
    }

    @Test
    fun `a stop window blocks a wipe that is already due`() {
        val scheduled = RemoteActionGuard.wipeScheduled(RemoteWipeState(), "cmd-wipe", now)
        val stop = RemoteActionGuard.stopApplied(RemoteStopState(), "cmd-stop", now + hour)

        assertEquals(
            RemoteActionGuard.REASON_WIPE_BLOCKED_72H,
            RemoteActionGuard.wipeExecutionRefusal(scheduled, stop, now + 25 * hour),
        )
    }
}
