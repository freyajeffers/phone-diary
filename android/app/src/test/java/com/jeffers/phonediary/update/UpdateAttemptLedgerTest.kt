package com.jeffers.phonediary.update

import com.jeffers.phonediary.data.UpdateStatusLedger
import com.jeffers.phonediary.data.UpdateStatusOutcome
import com.jeffers.phonediary.data.UpdateStatusState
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
    fun `attempt stores use independent scopes for curated packages`() {
        assertEquals(
            "phone_diary_update_attempts",
            UpdateAttemptStore.preferenceName(""),
        )
        assertEquals(
            "phone_diary_update_attempts:curated:com.example.reader",
            UpdateAttemptStore.preferenceName("curated:com.example.reader"),
        )
    }

    @Test
    fun `failed commit with no candidate does not create a halt record`() {
        val state = UpdateAttemptLedger.recordFailure(UpdateAttemptState(), 0)

        assertEquals(UpdateAttemptState(), state)
    }

    @Test
    fun `update status records no update and then an available candidate`() {
        val checked = UpdateStatusLedger.recordCheck(UpdateStatusState(), 1_000L, null)
        val available = UpdateStatusLedger.recordCheck(checked, 2_000L, 43)

        assertEquals(UpdateStatusOutcome.NO_UPDATE, checked.outcome)
        assertEquals(1_000L, checked.checkedAtEpochMillis)
        assertEquals(UpdateStatusOutcome.AVAILABLE, available.outcome)
        assertEquals(43, available.versionCode)
        assertEquals(2_000L, available.checkedAtEpochMillis)
    }

    @Test
    fun `an update waiting for a parent keeps its candidate and is not a failure`() {
        val available = UpdateStatusLedger.recordCheck(UpdateStatusState(), 1_000L, 43)
        // Stored as `outcome.name`, so this is also the value an upgrade reads back: the constant
        // is a wire value, and renaming it would silently show "never checked" instead.
        val waiting =
            UpdateStatusLedger.recordOutcome(
                state = available,
                checkedAtEpochMillis = 2_000L,
                outcome = UpdateStatusOutcome.AWAITING_PARENT,
            )

        assertEquals(UpdateStatusOutcome.AWAITING_PARENT, waiting.outcome)
        assertEquals(43, waiting.versionCode)
        assertEquals(2_000L, waiting.checkedAtEpochMillis)
        assertEquals("", waiting.detail)
    }

    @Test
    fun `update status records bounded outcome without storing raw failure text`() {
        val available = UpdateStatusLedger.recordCheck(UpdateStatusState(), 1_000L, 43)
        val failed =
            UpdateStatusLedger.recordOutcome(
                available,
                checkedAtEpochMillis = 3_000L,
                outcome = UpdateStatusOutcome.FAILED,
                candidateVersionCode = 43,
                detail = "IOException",
            )

        assertEquals(UpdateStatusOutcome.FAILED, failed.outcome)
        assertEquals(43, failed.versionCode)
        assertEquals("IOException", failed.detail)
        assertEquals("failure", UpdateStatusLedger.safeDetail("token=secret"))
        assertEquals("", UpdateStatusLedger.safeDetail(""))
        assertEquals("", UpdateStatusLedger.safeDetail("   "))
    }

    @Test
    fun `a curated result lands in the ledger the submit path reads`() {
        // R12-AN-06: the two call sites used to spell the scope by hand, and only one of them
        // wrote the result. A result recorded elsewhere is a failure the next attempt never
        // learns about, so the updater re-submitted the same package on every sync.
        val scope = UpdateAttemptStore.curatedScope("com.example.browser")
        assertEquals("curated:com.example.browser", scope)

        var state = UpdateAttemptState()
        state = UpdateAttemptLedger.recordSubmitted(state, 2026120102)
        assertTrue(UpdateAttemptLedger.canAttempt(state, 2026120102))
        state = UpdateAttemptLedger.recordFailure(state, 2026120102)
        state = UpdateAttemptLedger.recordFailure(state, 2026120102)
        assertFalse(
            "two async rejections halt the loop",
            UpdateAttemptLedger.canAttempt(state, 2026120102),
        )
    }
}
