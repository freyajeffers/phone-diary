package com.jeffers.phonediary.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PolicyFailureWindowTest {
    @Test
    fun `three failures inside ten minutes request rollback`() {
        var state = PolicyFailureWindow.State()
        var rollback = false
        listOf(0L, 60_000L, 120_000L).forEach { at ->
            val result = PolicyFailureWindow.record(state, at)
            state = result.first
            rollback = result.second
        }
        assertTrue(rollback)
    }

    @Test
    fun `old failure does not count and success resets`() {
        var state = PolicyFailureWindow.State(listOf(0L))
        val result = PolicyFailureWindow.record(state, 11 * 60 * 1000L)
        assertFalse(result.second)
        assertTrue(result.first.failures.single() == 11 * 60 * 1000L)
        assertTrue(PolicyFailureWindow.success().failures.isEmpty())
    }
}
