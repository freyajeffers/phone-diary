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
}
