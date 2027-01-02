package com.jeffers.phonediary.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The arithmetic a child reads. Every case here is one where a wrong number would be
 * believable: an exhausted budget, a rounding boundary, and a rule that has no budget
 * at all and must never be shown as one.
 */
class LimitsSummaryTest {
    private fun rows(
        rules: Map<String, Int>,
        used: Map<String, Int> = emptyMap(),
    ) = LimitsSummary.rows(
        rules = rules,
        usedSeconds = { used[it] ?: 0 },
        label = { it.substringAfterLast('.') },
    )

    @Test
    fun `an unlimited rule is not a limit and is not listed`() {
        val listed = rows(mapOf("com.example.notes" to LimitsSummary.UNLIMITED))
        assertTrue("an unlimited rule must not appear as a limit", listed.isEmpty())
    }

    @Test
    fun `a spent budget says no time left, not a negative number`() {
        val row = rows(mapOf("com.example.social" to 3600), mapOf("com.example.social" to 5000)).single()
        assertEquals(0, row.remainingSeconds)
        assertTrue(row.isSpent)
        assertEquals("No time left today", LimitsSummary.sentence(row))
    }

    @Test
    fun `remaining rounds up, because 30 seconds left is not zero minutes`() {
        val row = rows(mapOf("com.example.game" to 3600), mapOf("com.example.game" to 3570)).single()
        assertEquals(30, row.remainingSeconds)
        assertEquals("1 of 60 min left today", LimitsSummary.sentence(row))
    }

    @Test
    fun `a whole budget reads as the budget`() {
        val row = rows(mapOf("com.example.video" to 5400)).single()
        assertEquals("90 of 90 min left today", LimitsSummary.sentence(row))
    }

    @Test
    fun `the tightest budget comes first`() {
        val listed =
            rows(
                mapOf("com.example.chat" to 5400, "com.example.game" to 1800),
                mapOf("com.example.chat" to 3000, "com.example.game" to 600),
            )
        assertEquals(listOf("game", "chat"), listed.map { it.label })
    }

    @Test
    fun `a removed app keeps its rule but states no quota`() {
        val listed =
            LimitsSummary
                .rows(
                    rules = mapOf("com.example.gone" to 1800),
                    usedSeconds = { 600 },
                    label = { "An app that is no longer on this phone" },
                    installed = { false },
                ).single()
        assertEquals(
            "This limit no longer applies — the app was removed",
            LimitsSummary.sentence(listed),
        )
    }

    @Test
    fun `apps still on the phone are listed before rules for removed ones`() {
        val listed =
            LimitsSummary.rows(
                rules = mapOf("com.example.gone" to 3600, "com.example.here" to 3600),
                usedSeconds = { 0 },
                label = { it.substringAfterLast('.') },
                installed = { it == "com.example.here" },
            )
        assertEquals(listOf("here", "gone"), listed.map { it.label })
    }

    @Test
    fun `an app with no usage recorded is not treated as missing`() {
        val listed = rows(mapOf("com.example.new" to 1800))
        assertEquals(1, listed.size)
        assertEquals("30 of 30 min left today", LimitsSummary.sentence(listed.single()))
    }

    @Test
    fun `a granted request raises the number the child reads`() {
        // The screen used to show the policy's limit while the guard enforced limit plus
        // bonus, so a child was told "30 of 30 min left" and blocked at 118 minutes.
        val listed =
            LimitsSummary.rows(
                rules = mapOf("com.example.chat" to 30),
                usedSeconds = { 2000 },
                label = { "chat" },
                budgetSeconds = { 133 * 60 },
            )
        // 133 granted minutes against 33 used: the screen must show the grant, not the
        // 30-minute policy limit it used to print.
        assertEquals("100 of 133 min left today", LimitsSummary.sentence(listed.single()))
    }

    @Test
    fun `the same numbers the guard uses produce a spent row, not a full one`() {
        val listed =
            LimitsSummary.rows(
                rules = mapOf("com.example.chat" to 30),
                usedSeconds = { 7134 },
                label = { "chat" },
                budgetSeconds = { 30 * 60 },
            )
        assertEquals("No time left today", LimitsSummary.sentence(listed.single()))
    }

    @Test
    fun `describe exposes structured status for localized formatting`() {
        val removed =
            LimitsSummary
                .rows(
                    rules = mapOf("com.example.gone" to 1800),
                    usedSeconds = { 600 },
                    label = { "gone" },
                    installed = { false },
                ).single()
        val spent = rows(mapOf("com.example.social" to 3600), mapOf("com.example.social" to 5000)).single()
        val active = rows(mapOf("com.example.game" to 3600), mapOf("com.example.game" to 3570)).single()

        assertEquals(LimitSentence.Removed, LimitsSummary.describe(removed))
        assertEquals(LimitSentence.Spent, LimitsSummary.describe(spent))
        assertEquals(LimitSentence.Remaining(remainingMinutes = 1, budgetMinutes = 60), LimitsSummary.describe(active))
    }
}
