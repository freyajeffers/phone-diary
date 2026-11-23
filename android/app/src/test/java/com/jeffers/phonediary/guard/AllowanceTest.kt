package com.jeffers.phonediary.guard

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A granted request must be worth the minutes it promises, which is where the first
 * implementation failed on a real handset: fifteen minutes were added to a day already
 * forty minutes over, `used < budget` stayed false, and the block screen was still there
 * when the child tapped "Ask for 15 more minutes" and the parent approved it.
 */
class AllowanceTest {

    @Test
    fun `a child inside their allowance gets the extra minutes on top`() {
        // 30-minute limit, 10 minutes used, 15 granted: the day's allowance is 45 minutes.
        assertEquals(
            45 * 60,
            Allowance.effectiveBudgetSeconds(limitSeconds = 30 * 60, bonusMinutes = 15, floorSeconds = 0),
        )
    }

    @Test
    fun `a child already over the limit gets the granted minutes from now`() {
        // 1-minute limit, 44 minutes used, 15 granted: the promise is 15 minutes from the
        // grant, not 16 minutes of allowance they passed long ago.
        val used = 44 * 60
        val floor = Allowance.floorForGrant(usedSeconds = used, minutes = 15)
        assertEquals(used + 15 * 60, Allowance.effectiveBudgetSeconds(limitSeconds = 60, bonusMinutes = 15, floorSeconds = floor))
        assertEquals(59 * 60, floor)
    }

    @Test
    fun `the larger of the two applies, so a floor never narrows an allowance`() {
        // Someone who has used very little keeps the generous daily allowance.
        assertEquals(
            60 * 60,
            Allowance.effectiveBudgetSeconds(limitSeconds = 60 * 60, bonusMinutes = 0, floorSeconds = 5 * 60),
        )
    }

    @Test
    fun `a refund or a malformed negative grant cannot reduce the day`() {
        assertEquals(
            10 * 60,
            Allowance.effectiveBudgetSeconds(limitSeconds = 10 * 60, bonusMinutes = -30, floorSeconds = 0),
        )
        assertEquals(0, Allowance.floorForGrant(usedSeconds = -5, minutes = -1))
    }
}
