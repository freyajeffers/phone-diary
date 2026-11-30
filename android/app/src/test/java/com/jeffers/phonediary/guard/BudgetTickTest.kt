package com.jeffers.phonediary.guard

import org.junit.Assert.assertEquals
import org.junit.Test

class BudgetTickTest {
    @Test
    fun `timer wakes at the remaining whole second when it is under a minute`() {
        assertEquals(1_000L, BudgetTick.delayMillis(remainingSeconds = 1))
        assertEquals(30_000L, BudgetTick.delayMillis(remainingSeconds = 30))
    }

    @Test
    fun `timer is capped at one minute for larger remaining budgets`() {
        assertEquals(BudgetTick.MAX_DELAY_MILLIS, BudgetTick.delayMillis(remainingSeconds = 60))
        assertEquals(BudgetTick.MAX_DELAY_MILLIS, BudgetTick.delayMillis(remainingSeconds = 61))
    }

    @Test
    fun `an exhausted budget does not create a tight retry loop`() {
        assertEquals(BudgetTick.MAX_DELAY_MILLIS, BudgetTick.delayMillis(remainingSeconds = 0))
        assertEquals(BudgetTick.MAX_DELAY_MILLIS, BudgetTick.delayMillis(remainingSeconds = -1))
    }
}
