package com.jeffers.phonediary.sync

import com.jeffers.phonediary.data.DeviceEvent
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the recovery does with an isolation's verdict, tested without a phone or a server.
 *
 * The search in [PoisonPill] answers three ways, and each answer has exactly one correct
 * response. The one that matters is the middle case: a probe that failed transiently says
 * nothing about the event it carried, so "no verdict" must reach the queue as a retry and
 * never as a deletion. Dropping an event is the one loss the queue cannot hide, so this
 * pins the mapping rather than trusting the shape of an `if` chain.
 *
 * The isolation values are built directly: `Isolation` is a data class, so the branch each
 * case takes can be stated as a fact instead of being inferred from a fake server.
 */
class PoisonPillRecoveryTest {
    private fun event(id: String): DeviceEvent =
        DeviceEvent(
            eventId = id,
            eventType = "NOTIFICATION_POSTED",
            observedAt = "2026-12-07T10:00:00Z",
            payload = JsonObject(emptyMap()),
        )

    private fun isolation(
        accepted: List<DeviceEvent> = emptyList(),
        rejected: List<DeviceEvent> = emptyList(),
        probes: Int = 1,
        halted: Boolean = false,
        exhausted: Boolean = false,
    ) = PoisonPill.Isolation(
        accepted = accepted,
        rejected = rejected,
        probes = probes,
        halted = halted,
        exhausted = exhausted,
    )

    @Test
    fun `a probe without a verdict retries and names nothing`() {
        val recovery = PoisonPill.recoveryFor(isolation(accepted = listOf(event("e1")), probes = 3, halted = true))

        assertEquals(PoisonPill.Recovery.RetryInconclusive, recovery)
    }

    @Test
    fun `an inconclusive answer outranks a culprit the search had already found`() {
        // The search can be holding a rejection and still halt on a later probe. Halting is
        // the stronger fact: nothing may be dropped on a pass that never finished.
        val recovery =
            PoisonPill.recoveryFor(
                isolation(rejected = listOf(event("bad")), probes = 4, halted = true),
            )

        assertEquals(PoisonPill.Recovery.RetryInconclusive, recovery)
    }

    @Test
    fun `a batch with no single culprit retries and blames nobody`() {
        val recovery = PoisonPill.recoveryFor(isolation(accepted = listOf(event("e1"), event("e2")), probes = 5))

        assertEquals(PoisonPill.Recovery.RetryNoBlame, recovery)
    }

    @Test
    fun `a named row is the only case that quarantines`() {
        val bad = listOf(event("bad1"), event("bad2"))
        val recovery = PoisonPill.recoveryFor(isolation(accepted = listOf(event("ok")), rejected = bad, probes = 6))

        assertTrue(recovery is PoisonPill.Recovery.Quarantine)
        assertEquals(bad, (recovery as PoisonPill.Recovery.Quarantine).rejected)
        assertTrue("a search that finished is not partial", !recovery.partial)
    }

    @Test
    fun `an empty batch has no verdict and no culprit`() {
        assertEquals(PoisonPill.Recovery.RetryNoBlame, PoisonPill.recoveryFor(isolation()))
    }

    @Test
    fun `a search that runs out of probes after naming a row still sets that row aside`() {
        // R12-A1-05: the old ceiling turned "more bad rows than the budget covers" into an
        // endless retry of the same batch. A partial answer is still an answer, and each pass
        // that sets one row aside gets the queue closer to moving.
        val recovery =
            PoisonPill.recoveryFor(
                isolation(rejected = listOf(event("bad")), probes = 96, exhausted = true),
            )

        assertTrue(recovery is PoisonPill.Recovery.Quarantine)
        assertEquals(listOf("bad"), (recovery as PoisonPill.Recovery.Quarantine).rejected.map { it.eventId })
        assertTrue("the caller is told the search stopped early", recovery.partial)
    }

    @Test
    fun `a search that runs out of probes without naming anything drops nothing`() {
        assertEquals(
            PoisonPill.Recovery.RetryUnresolved,
            PoisonPill.recoveryFor(isolation(accepted = listOf(event("ok")), probes = 96, exhausted = true)),
        )
    }

    @Test
    fun `an inconclusive probe still outranks a partially named search`() {
        assertEquals(
            PoisonPill.Recovery.RetryInconclusive,
            PoisonPill.recoveryFor(
                isolation(rejected = listOf(event("bad")), probes = 96, halted = true, exhausted = true),
            ),
        )
    }
}
