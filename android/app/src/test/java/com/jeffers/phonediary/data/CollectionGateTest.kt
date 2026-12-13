package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The one-way stop (R9-SM-01).
 *
 * The invariants that matter: the first stop owns the clock, a resume that predates the stop does
 * not reopen anything, and a second stop cannot make collection look like it kept running.
 */
class CollectionGateTest {
    private fun stop(
        commandId: String = "cmd-1",
        at: Long = 1_000L,
        reason: String = "parent_emergency_stop",
    ) = CollectionGate.StopReceipt(commandId, at, reason)

    private fun resume(
        commandId: String = "cmd-2",
        at: Long = 2_000L,
    ) = CollectionGate.ResumeReceipt(commandId, at)

    @Test
    fun `an untouched gate is open`() {
        assertTrue(CollectionGate.open(CollectionGateState()))
    }

    @Test
    fun `a stop closes the gate and records who ordered it`() {
        val state = CollectionGate.stop(CollectionGateState(), stop())

        assertFalse(CollectionGate.open(state))
        assertEquals(1_000L, state.since)
        assertEquals("cmd-1", state.commandId)
        assertEquals("parent_emergency_stop", state.reason)
    }

    @Test
    fun `the first stop keeps the clock even when a second arrives`() {
        val first = CollectionGate.stop(CollectionGateState(), stop(at = 1_000L))
        val second = CollectionGate.stop(first, stop(commandId = "cmd-9", at = 5_000L))

        assertEquals(first, second)
    }

    @Test
    fun `a resume only reopens a closed gate`() {
        val closed = CollectionGate.stop(CollectionGateState(), stop())

        assertEquals(CollectionGateState(), CollectionGate.resume(closed, resume()))
        assertEquals(CollectionGateState(), CollectionGate.resume(CollectionGateState(), resume()))
    }

    @Test
    fun `a resume issued before the stop cannot reopen the gate`() {
        val closed = CollectionGate.stop(CollectionGateState(), stop(at = 1_000L))

        val attempted = CollectionGate.resume(closed, resume(at = 500L))

        assertFalse(CollectionGate.open(attempted))
        assertEquals(closed, attempted)
    }

    @Test
    fun `a receipt must name its command`() {
        val blank = runCatching { stop(commandId = "  ") }
        val blankResume = runCatching { resume(commandId = "") }

        assertTrue(blank.isFailure)
        assertTrue(blankResume.isFailure)
    }
}
