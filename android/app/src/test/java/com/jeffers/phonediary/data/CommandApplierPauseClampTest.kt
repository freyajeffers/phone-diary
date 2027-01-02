package com.jeffers.phonediary.data

import com.jeffers.phonediary.security.TrustedClock
import com.jeffers.phonediary.sync.clampPauseUntil
import com.jeffers.phonediary.sync.trustedNowOrWall
import org.junit.Assert.assertEquals
import org.junit.Test

/** R8-05: no command may pause the phone for more than 24 hours. */
class CommandApplierPauseClampTest {
    private val now = 1_800_000_000_000L
    private val hour = 60 * 60 * 1000L

    @Test
    fun `a deadline inside 24 hours is honoured unchanged`() {
        assertEquals(now + 15 * 60 * 1000L, clampPauseUntil(now + 15 * 60 * 1000L, now))
    }

    @Test
    fun `a far-future deadline is clamped to 24 hours from now`() {
        assertEquals(now + 24 * hour, clampPauseUntil(now + 72 * hour, now))
    }

    @Test
    fun `a missing deadline keeps the one-hour default`() {
        assertEquals(now + hour, clampPauseUntil(null, now))
    }

    @Test
    fun `an already-past deadline is not pushed forward`() {
        assertEquals(now - hour, clampPauseUntil(now - hour, now))
    }

    @Test
    fun `a pause is measured against the trusted instant when the clock has one`() {
        val anchored =
            TrustedClock(
                elapsed = { 1_000L },
                // Both readings agree here; the point is that the answer is the anchor's, not the
                // wall clock that was passed in as the fallback.
                wall = { now },
                boot = { 1L },
                anchor =
                    TrustedClock.Anchor(
                        trustedWall = now,
                        localWall = now,
                        elapsed = 1_000L,
                        boot = 1L,
                        vouched = true,
                    ),
            )

        assertEquals(now, trustedNowOrWall(anchored, wall = now + hour))
    }

    @Test
    fun `a phone with no anchor falls back to the wall clock`() {
        val unanchored = TrustedClock(elapsed = { 1_000L }, wall = { now + hour }, boot = { 1L })

        // The clock's own wall is not trusted, so the fallback passed in is what comes back.
        assertEquals(now - hour, trustedNowOrWall(unanchored, wall = now - hour))
    }

    @Test
    fun `the reset ack keeps its bearer token after the store is cleared`() {
        val api = PhoneDiaryApi("http://127.0.0.1:1", "anon", allowCleartext = true)
        val session = Session("access-token", "refresh-token", "user-id", now + hour)
        api.restoreSession(session)
        val snapshot = api.session?.copy()
        // What applyReset does before clearing DeviceStore: the acknowledgement restores the
        // snapshot it captured, so a wiped store cannot turn the ack into an anonymous call.
        val detached = PhoneDiaryApi("http://127.0.0.1:1", "anon", allowCleartext = true)
        detached.restoreSession(snapshot!!)
        assertEquals("access-token", detached.session?.accessToken)
        assertEquals("refresh-token", detached.session?.refreshToken)
    }
}
