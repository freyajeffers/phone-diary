package com.jeffers.phonediary.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R10-NET-02: a captive-portal DNS downgrade is a bounded window, not a state.
 *
 * The old restore worker retried for as long as the network failed to validate — which is the
 * one thing a hostile access point can guarantee. These pin the ceiling.
 */
class PrivateDnsFallbackTest {
    @Test
    fun `nothing happens when nothing is downgraded`() {
        assertEquals(
            PrivateDnsManager.FallbackAction.NONE,
            PrivateDnsManager.fallbackAction(
                fallbackActive = false,
                startedElapsedMs = 0,
                nowElapsedMs = 60_000,
                validated = false,
            ),
        )
    }

    @Test
    fun `a validated network restores immediately`() {
        assertEquals(
            PrivateDnsManager.FallbackAction.RESTORE,
            PrivateDnsManager.fallbackAction(
                fallbackActive = true,
                startedElapsedMs = 1_000,
                nowElapsedMs = 2_000,
                validated = true,
            ),
        )
    }

    @Test
    fun `inside the window an unvalidated network waits`() {
        assertEquals(
            PrivateDnsManager.FallbackAction.WAIT,
            PrivateDnsManager.fallbackAction(
                fallbackActive = true,
                startedElapsedMs = 0,
                nowElapsedMs = PrivateDnsManager.CEILING_MS - 1,
                validated = false,
            ),
        )
    }

    @Test
    fun `at the ceiling the locked host goes back whether or not the network validated`() {
        assertEquals(
            PrivateDnsManager.FallbackAction.RESTORE_AT_CEILING,
            PrivateDnsManager.fallbackAction(
                fallbackActive = true,
                startedElapsedMs = 0,
                nowElapsedMs = PrivateDnsManager.CEILING_MS,
                validated = false,
            ),
        )
    }

    @Test
    fun `a start that cannot be compared is treated as expired`() {
        // A reboot resets elapsedRealtime; the stored start is then larger than "now". The
        // ceiling must not become infinite because of it.
        assertEquals(
            PrivateDnsManager.FallbackAction.RESTORE_AT_CEILING,
            PrivateDnsManager.fallbackAction(
                fallbackActive = true,
                startedElapsedMs = 900_000,
                nowElapsedMs = 1_000,
                validated = false,
            ),
        )
    }

    @Test
    fun `a break-glass window is its own ceiling, and never longer than the design allows`() {
        // A code that names fifteen minutes opens the phone for fifteen minutes (R12-A8-07).
        val fiveMinutes = 5 * 60_000L
        assertEquals(
            PrivateDnsManager.FallbackAction.WAIT,
            PrivateDnsManager.fallbackAction(
                fallbackActive = true,
                startedElapsedMs = 0,
                nowElapsedMs = fiveMinutes - 1,
                validated = false,
                ceilingMs = fiveMinutes,
            ),
        )
        assertEquals(
            PrivateDnsManager.FallbackAction.RESTORE_AT_CEILING,
            PrivateDnsManager.fallbackAction(
                fallbackActive = true,
                startedElapsedMs = 0,
                nowElapsedMs = fiveMinutes,
                validated = false,
                ceilingMs = fiveMinutes,
            ),
        )
    }

    @Test
    fun `a caller cannot ask for a longer window than the ceiling`() {
        assertEquals(
            PrivateDnsManager.FallbackAction.RESTORE_AT_CEILING,
            PrivateDnsManager.fallbackAction(
                fallbackActive = true,
                startedElapsedMs = 0,
                nowElapsedMs = PrivateDnsManager.CEILING_MS,
                validated = false,
                ceilingMs = Long.MAX_VALUE,
            ),
        )
    }

    @Test
    fun `the ceiling is inside the five to fifteen minute band the audit asks for`() {
        val minutes = PrivateDnsManager.CEILING_MS / 60_000L
        assertTrue("ceiling was $minutes minutes", minutes in 5..15)
        assertTrue(PrivateDnsManager.FALLBACK_DELAY_MS <= PrivateDnsManager.CEILING_MS)
    }
}
