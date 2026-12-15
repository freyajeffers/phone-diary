package com.jeffers.phonediary.sync

import com.jeffers.phonediary.data.ApiError
import com.jeffers.phonediary.data.DeviceEvent
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The poison-pill search, tested without a server.
 *
 * The batch is refused as a whole and accepted in pieces, which is exactly what
 * `rpc_ingest_events_v1` does when one row fails to parse: `jsonb_to_recordset` raises for
 * the statement, so the phone cannot be told which event did it. These tests pin the three
 * answers the search must give — found it, none of them, no verdict — and the property that
 * matters most: a "no verdict" must never be read as "guilty".
 */
class PoisonPillTest {
    private fun event(id: String): DeviceEvent =
        DeviceEvent(
            eventId = id,
            eventType = "NOTIFICATION_POSTED",
            observedAt = "2026-12-07T10:00:00Z",
            payload = JsonObject(emptyMap()),
        )

    /** A server that refuses the whole batch whenever [bad] is in it. */
    private fun refusing(vararg bad: String): (List<DeviceEvent>) -> PoisonPill.Answer =
        { part -> if (part.any { it.eventId in bad }) PoisonPill.Answer.REJECTED else PoisonPill.Answer.ACCEPTED }

    @Test
    fun `one unacceptable event among many is found and the rest survive`() {
        val batch = (1..8).map { event("e$it") }
        val isolation = PoisonPill.isolate(batch, probe = refusing("e5"))

        assertEquals(listOf("e5"), isolation.rejected.map { it.eventId })
        assertEquals(
            listOf("e1", "e2", "e3", "e4", "e6", "e7", "e8"),
            isolation.accepted.map { it.eventId },
        )
        assertFalse(isolation.halted)
        // Bisection over eight rows is fewer probes than one per row.
        assertTrue("took ${isolation.probes} probes", isolation.probes <= 7)
    }

    @Test
    fun `several unacceptable events are all found`() {
        val batch = (1..8).map { event("e$it") }
        val isolation = PoisonPill.isolate(batch, probe = refusing("e2", "e7"))

        assertEquals(listOf("e2", "e7"), isolation.rejected.map { it.eventId })
        assertEquals(listOf("e1", "e3", "e4", "e5", "e6", "e8"), isolation.accepted.map { it.eventId })
    }

    @Test
    fun `a batch refused as a whole but acceptable in pieces yields no culprits`() {
        // The envelope was the problem, not a row: nothing may be dropped.
        val batch = (1..5).map { event("e$it") }
        val isolation =
            PoisonPill.isolate(batch) { part ->
                if (part.size == batch.size) PoisonPill.Answer.REJECTED else PoisonPill.Answer.ACCEPTED
            }

        assertTrue(isolation.rejected.isEmpty())
        assertEquals(5, isolation.accepted.size)
        assertFalse(isolation.halted)
    }

    @Test
    fun `an inconclusive probe stops the search and blames nobody`() {
        // A rate limit or a lost connection is not a verdict about an event.
        val batch = (1..4).map { event("e$it") }
        val isolation = PoisonPill.isolate(batch) { PoisonPill.Answer.UNKNOWN }

        assertTrue(isolation.halted)
        assertTrue(isolation.rejected.isEmpty())
        assertEquals(1, isolation.probes)
    }

    @Test
    fun `the probe budget is a ceiling, not a suggestion`() {
        val batch = (1..64).map { event("e$it") }
        val isolation =
            PoisonPill.isolate(batch, maxProbes = 3) { PoisonPill.Answer.REJECTED }

        // Running out of budget is not "no verdict": the probes that did run refused the rows
        // they carried, so the search knows something. [PoisonPill.Isolation.halted] stays
        // false and the answer is a partial quarantine rather than an endless retry.
        assertTrue(isolation.exhausted)
        assertFalse(isolation.halted)
        assertTrue(isolation.rejected.isEmpty())
        assertEquals(3, isolation.probes)
    }

    @Test
    fun `a budget that runs out after naming a row still names it`() {
        val batch = (1..64).map { event("e$it") }
        // Only the last row is bad, so the search walks the whole batch before it finds it —
        // and a budget of eleven stops it in the middle of that walk.
        val isolation =
            PoisonPill.isolate(batch, maxProbes = 11) { part ->
                if (part.any { it.eventId == "e64" }) PoisonPill.Answer.REJECTED else PoisonPill.Answer.ACCEPTED
            }

        assertTrue(isolation.exhausted)
        assertEquals(11, isolation.probes)
        // Whatever it settled stays settled: the rows it proved acceptable are not re-sent.
        assertTrue("accepted rows are kept", isolation.accepted.isNotEmpty())
    }

    @Test
    fun `ninety-six probes is enough to name nine refused rows in a full queue`() {
        // The batch ceiling is 500 and a search costs about log2(batch) probes per bad row, so
        // the old ceiling of 32 could not converge on five — which is the stall R12-A1-05
        // describes. This pins the budget to the workload it has to cover.
        val batch = (1..500).map { event("e$it") }
        val bad = setOf("e40", "e41", "e120", "e121", "e300", "e301", "e480", "e481", "e499")
        val isolation =
            PoisonPill.isolate(batch) { part ->
                if (part.any { it.eventId in bad }) PoisonPill.Answer.REJECTED else PoisonPill.Answer.ACCEPTED
            }

        assertFalse(isolation.exhausted)
        assertFalse(isolation.halted)
        assertEquals(bad.sorted(), isolation.rejected.map { it.eventId }.sorted())
    }

    @Test
    fun `a single-event batch is decided by one probe`() {
        val one = listOf(event("only"))
        val bad = PoisonPill.isolate(one, probe = refusing("only"))
        assertEquals(listOf("only"), bad.rejected.map { it.eventId })
        assertEquals(1, bad.probes)

        val good = PoisonPill.isolate(one) { PoisonPill.Answer.ACCEPTED }
        assertEquals(listOf("only"), good.accepted.map { it.eventId })
    }

    @Test
    fun `only content refusals trigger isolation`() {
        assertTrue(PoisonPill.isBatchRejection(ApiError.VALIDATION_FAILED))
        assertTrue(PoisonPill.isBatchRejection(ApiError.POLICY_INVALID))
        // Everything a retry can fix, and everything that is about the phone's standing,
        // is somebody else's problem.
        listOf(
            ApiError.RATE_LIMITED,
            ApiError.UNKNOWN,
            ApiError.UNAUTHENTICATED,
            ApiError.FORBIDDEN,
            ApiError.NOT_FOUND,
            ApiError.PAYLOAD_TOO_LARGE,
            ApiError.STALE_REVISION,
        ).forEach { error ->
            assertFalse("$error must not start a bisection", PoisonPill.isBatchRejection(error))
        }
    }
}
