package com.jeffers.phonediary.push

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PushRegistrationReconcilerTest {
    @Test
    fun `reconciliation runs when no prior attempt exists`() {
        assertTrue(PushRegistrationReconciler.shouldAttempt(lastAttemptAt = 0L, now = 1L))
    }

    @Test
    fun `reconciliation is throttled inside the sync interval`() {
        val last = 1_000L

        assertFalse(
            PushRegistrationReconciler.shouldAttempt(
                lastAttemptAt = last,
                now = last + PushRegistrationReconciler.INTERVAL_MS - 1,
            ),
        )
    }

    @Test
    fun `reconciliation runs after the sync interval`() {
        val last = 1_000L

        assertTrue(
            PushRegistrationReconciler.shouldAttempt(
                lastAttemptAt = last,
                now = last + PushRegistrationReconciler.INTERVAL_MS,
            ),
        )
    }
}
