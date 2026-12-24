package com.jeffers.phonediary.admin

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.Instant

/**
 * The deactivation time the phone reports with the admin state.
 *
 * The platform answers "is the admin on", never "when did it go off", and the reporting
 * path only learns the answer when it asks. This pins the one decision that has to be
 * remembered: the first observation of an off admin stamps the clock, a later report keeps
 * that time rather than re-stamping it, and reactivating clears it so the next deactivation
 * gets its own moment. The "never observed active" case is the other half: a phone that was
 * already off before its first observation has no time to give, and the server accepts a
 * null deactivation for an inactive admin.
 *
 * The facts are injected so the transition can be pinned without a DevicePolicyManager; the
 * production source of those facts is [UserSpaceAdminOffer.read].
 */
@RunWith(RobolectricTestRunner::class)
class UserSpaceAdminReportingTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    private fun facts(active: Boolean) =
        UserSpaceAdminOffer.Facts(
            isDeviceOwner = false,
            adminActive = active,
            hasPublishedPolicy = true,
        )

    @Test
    fun `a phone that never observed the admin active reports no deactivation time`() {
        val snapshot = UserSpaceAdminReporting.snapshot(context) { facts(active = false) }!!

        assertNull(snapshot.deactivatedAt)
        assertEquals(false, snapshot.adminActive)
        assertEquals(true, snapshot.hasPublishedPolicy)
    }

    @Test
    fun `the first observation of a deactivation stamps it and later reports keep it`() {
        var active = true

        val activeSnapshot = UserSpaceAdminReporting.snapshot(context) { facts(active) }!!
        assertNull(activeSnapshot.deactivatedAt)

        active = false
        val deactivated = UserSpaceAdminReporting.snapshot(context) { facts(active) }!!
        assertNotNull(deactivated.deactivatedAt)
        Instant.parse(deactivated.deactivatedAt!!)

        val stillOff = UserSpaceAdminReporting.snapshot(context) { facts(active) }!!
        assertEquals(deactivated.deactivatedAt, stillOff.deactivatedAt)
    }

    @Test
    fun `reactivating drops the deactivation time and the next deactivation gets a fresh one`() {
        var active = true
        UserSpaceAdminReporting.snapshot(context) { facts(active) }

        active = false
        val deactivated = UserSpaceAdminReporting.snapshot(context) { facts(active) }!!
        assertNotNull(deactivated.deactivatedAt)

        active = true
        val activeAgain = UserSpaceAdminReporting.snapshot(context) { facts(active) }!!
        assertNull(activeAgain.deactivatedAt)
        assertEquals(true, activeAgain.adminActive)

        active = false
        val secondDeactivation = UserSpaceAdminReporting.snapshot(context) { facts(active) }!!
        assertNotNull(secondDeactivation.deactivatedAt)
    }

    @Test
    fun `an unreadable admin state is omitted rather than guessed`() {
        val snapshot = UserSpaceAdminReporting.snapshot(context) { throw IllegalStateException("no device policy manager") }
        assertNull(snapshot)
    }

    @Test
    fun `nextObservation reports no time for an off phone that was never observed on`() {
        val observation =
            UserSpaceAdminReporting.nextObservation(
                previousActive = false,
                previousDeactivatedAt = null,
                active = false,
                nowEpochMillis = 1_000L,
            )

        assertEquals(false, observation.active)
        assertNull(observation.deactivatedAt)
    }

    @Test
    fun `nextObservation keeps the previous deactivation while still off`() {
        val previous = "2026-12-24T05:30:00Z"
        val observation =
            UserSpaceAdminReporting.nextObservation(
                previousActive = false,
                previousDeactivatedAt = previous,
                active = false,
                nowEpochMillis = 2_000L,
            )

        assertEquals(false, observation.active)
        assertEquals(previous, observation.deactivatedAt)
    }

    @Test
    fun `nextObservation stamps the clock when the admin goes off`() {
        val now = 1_796_745_600_000L
        val observation =
            UserSpaceAdminReporting.nextObservation(
                previousActive = true,
                previousDeactivatedAt = null,
                active = false,
                nowEpochMillis = now,
            )

        assertEquals(false, observation.active)
        assertEquals(Instant.ofEpochMilli(now).toString(), observation.deactivatedAt)
    }

    @Test
    fun `nextObservation clears the time when the admin comes back`() {
        val observation =
            UserSpaceAdminReporting.nextObservation(
                previousActive = false,
                previousDeactivatedAt = "2026-12-24T05:30:00Z",
                active = true,
                nowEpochMillis = 1_796_745_600_000L,
            )

        assertEquals(true, observation.active)
        assertNull(observation.deactivatedAt)
    }
}
