package com.jeffers.phonediary.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnavailableChecksTest {
    @Test
    fun `an empty list still says something`() {
        assertEquals("unknown", unavailableChecksLabel(emptyList()))
    }

    @Test
    fun `a short list is named in full`() {
        val errors = listOf("hidden:com.example.a", "vpn", "frp")

        assertEquals("hidden:com.example.a, vpn, frp", unavailableChecksLabel(errors))
    }

    @Test
    fun `a long list names ten checks, counts the rest and keeps the failure class`() {
        val errors =
            (1..69).map { index -> "suspended:com.example.preload$index" } +
                listOf("hidden:com.example.hidden")

        val label = unavailableChecksLabel(errors)

        assertTrue(label, label.startsWith("suspended:com.example.preload1, suspended:com.example.preload2"))
        assertTrue(label, label.contains("suspended:com.example.preload10"))
        assertFalse(label, label.contains("suspended:com.example.preload11"))
        assertTrue(label, label.contains("60 more"))
        assertTrue(label, label.contains("70 checks"))
        assertTrue(label, label.contains("hidden"))
        assertTrue(label, label.contains("suspended"))
    }

    @Test
    fun `exactly the limit needs no summary`() {
        val errors = (1..UNAVAILABLE_CHECK_LIMIT).map { index -> "policy:$index" }

        assertEquals(errors.joinToString(), unavailableChecksLabel(errors))
    }

    @Test
    fun `summarizeUnavailableChecks returns structured states for localized formatting`() {
        assertEquals(UnavailableChecksSummary.Unknown, summarizeUnavailableChecks(emptyList()))
        assertEquals(
            UnavailableChecksSummary.Complete("vpn, frp"),
            summarizeUnavailableChecks(listOf("vpn", "frp")),
        )
        val errors =
            (1..12).map { index -> "suspended:com.example.app$index" } +
                listOf("hidden:com.example.hidden")
        assertEquals(
            UnavailableChecksSummary.Truncated(
                named = errors.take(UNAVAILABLE_CHECK_LIMIT).joinToString(),
                remainingCount = 3,
                totalCount = 13,
                classes = "hidden, suspended",
            ),
            summarizeUnavailableChecks(errors),
        )
    }
}
