package com.jeffers.phonediary.limits

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R10-ADV1-03: the guard is needed when the policy asks for *any* enforcement, and the two
 * silent accesses are reported by name.
 */
class GuardAccessTest {
    @Test
    fun `a bedtime or a pause is enforcement even with no numbered limit`() {
        // This is the defect: `paused()` asked only whether per-app limits existed, so a family
        // whose rules were a bedtime and a pause never noticed the service was off.
        assertTrue(GuardAccess.guardNeeded(hasLimits = false, bedtime = true, focus = false, pauseScopeAll = false))
        assertTrue(GuardAccess.guardNeeded(hasLimits = false, bedtime = false, focus = true, pauseScopeAll = false))
        assertTrue(GuardAccess.guardNeeded(hasLimits = false, bedtime = false, focus = false, pauseScopeAll = true))
        assertTrue(GuardAccess.guardNeeded(hasLimits = true, bedtime = false, focus = false, pauseScopeAll = false))
        // A policy that asks for nothing is not "paused": the notice must stay meaningful.
        assertFalse(GuardAccess.guardNeeded(hasLimits = false, bedtime = false, focus = false, pauseScopeAll = false))
    }

    @Test
    fun `only the accesses this policy needs are reported`() {
        assertEquals(
            listOf(GuardAccess.Access.ACCESSIBILITY),
            GuardAccess.revocations(
                accessibilityOn = false,
                notificationAccessOn = false,
                usageAccessOn = false,
                needsNotificationAccess = false,
                needsUsageAccess = false,
            ),
        )
        assertEquals(
            listOf(
                GuardAccess.Access.ACCESSIBILITY,
                GuardAccess.Access.NOTIFICATION_LISTENER,
                GuardAccess.Access.USAGE_ACCESS,
            ),
            GuardAccess.revocations(
                accessibilityOn = false,
                notificationAccessOn = false,
                usageAccessOn = false,
                needsNotificationAccess = true,
                needsUsageAccess = true,
            ),
        )
        // Everything on: nothing to report, which is the common case.
        assertTrue(
            GuardAccess
                .revocations(
                    accessibilityOn = true,
                    notificationAccessOn = true,
                    usageAccessOn = true,
                    needsNotificationAccess = true,
                    needsUsageAccess = true,
                ).isEmpty(),
        )
    }

    @Test
    fun `each revocation names one switch and one capability`() {
        // The notice has to point at a setting a person can find, and the server has to be able
        // to name the same capability the phone reported.
        assertEquals("accessibility", GuardAccess.Access.ACCESSIBILITY.capability)
        assertEquals("notification_access", GuardAccess.Access.NOTIFICATION_LISTENER.capability)
        assertEquals("usage_access", GuardAccess.Access.USAGE_ACCESS.capability)
        GuardAccess.Access.entries.forEach { access ->
            assertTrue("${access.name} needs a sentence", access.sentence.isNotBlank())
        }
    }
}
