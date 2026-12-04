package com.jeffers.phonediary.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateAttemptLedgerTest {
    @Test
    fun `a candidate is allowed twice and halted on the third attempt`() {
        val first = UpdateAttemptLedger.recordFailure(UpdateAttemptState(), 42)
        val second = UpdateAttemptLedger.recordFailure(first, 42)

        assertEquals(1, first.failedCommits)
        assertTrue(UpdateAttemptLedger.canAttempt(first, 42))
        assertEquals(2, second.failedCommits)
        assertTrue(second.halted)
        assertFalse(UpdateAttemptLedger.canAttempt(second, 42))
    }

    @Test
    fun `a different version resets the failed candidate budget`() {
        val halted = UpdateAttemptState(versionCode = 42, failedCommits = 2, halted = true)

        val next = UpdateAttemptLedger.recordSubmitted(halted, 43)

        assertEquals(UpdateAttemptState(versionCode = 43), next)
        assertTrue(UpdateAttemptLedger.canAttempt(next, 43))
    }

    @Test
    fun `successful commit clears the state only for the committed candidate`() {
        val state = UpdateAttemptState(versionCode = 42, failedCommits = 1)

        assertEquals(UpdateAttemptState(), UpdateAttemptLedger.recordSuccess(state, 42))
        assertEquals(state, UpdateAttemptLedger.recordSuccess(state, 41))
    }

    @Test
    fun `failed commit with no candidate does not create a halt record`() {
        val state = UpdateAttemptLedger.recordFailure(UpdateAttemptState(), 0)

        assertEquals(UpdateAttemptState(), state)
    }
}
