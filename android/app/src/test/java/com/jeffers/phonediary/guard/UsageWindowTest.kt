package com.jeffers.phonediary.guard

import org.junit.Assert.assertEquals
import org.junit.Test

class UsageWindowTest {
    @Test
    fun `subsecond remainder is preserved between guard ticks`() {
        val window = UsageWindow(packageName = "com.example.app", startedAtElapsedMillis = 1_000L)

        assertEquals(59, window.accrueWholeSeconds(nowElapsedMillis = 60_999L))
        assertEquals(1, window.accrueWholeSeconds(nowElapsedMillis = 61_000L))
    }

    @Test
    fun `a late sixty second tick reaches the exact budget`() {
        val window = UsageWindow(packageName = "com.example.app", startedAtElapsedMillis = 1_000L)

        assertEquals(60, window.accrueWholeSeconds(nowElapsedMillis = 61_250L))
        assertEquals(60, window.totalWholeSeconds(nowElapsedMillis = 61_250L))
    }

    @Test
    fun `total duration remains the full foreground interval after accrual`() {
        val window = UsageWindow(packageName = "com.example.app", startedAtElapsedMillis = 1_000L)

        window.accrueWholeSeconds(nowElapsedMillis = 60_999L)
        window.accrueWholeSeconds(nowElapsedMillis = 61_000L)

        assertEquals(120, window.totalWholeSeconds(nowElapsedMillis = 121_250L))
    }
}
