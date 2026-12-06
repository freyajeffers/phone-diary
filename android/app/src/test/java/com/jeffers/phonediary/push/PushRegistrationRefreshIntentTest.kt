package com.jeffers.phonediary.push

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PushRegistrationRefreshIntentTest {
    @Test
    fun `matching recent refresh callback suppresses old server cleanup`() {
        assertTrue(
            PushRegistrationRefreshIntentPolicy.suppressServerCleanup(
                storedInstance = "old-instance",
                storedAt = 1_000L,
                callbackInstance = "old-instance",
                now = 1_000L + 1_000L,
            ),
        )
    }

    @Test
    fun `different connector generation does not suppress cleanup`() {
        assertFalse(
            PushRegistrationRefreshIntentPolicy.suppressServerCleanup(
                storedInstance = "old-instance",
                storedAt = 1_000L,
                callbackInstance = "new-instance",
                now = 1_000L + 1_000L,
            ),
        )
    }

    @Test
    fun `expired refresh intent does not suppress cleanup`() {
        assertFalse(
            PushRegistrationRefreshIntentPolicy.suppressServerCleanup(
                storedInstance = "old-instance",
                storedAt = 1_000L,
                callbackInstance = "old-instance",
                now = 1_000L + PushRegistrationRefreshIntentPolicy.MAX_AGE_MS + 1,
            ),
        )
    }
}
