package com.jeffers.phonediary.ui

import android.content.Context
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertRangeInfoEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Rendered semantics for the limit row's progress, the contract [LimitsSection] hands to
 * `PdLimitProgressRow`.
 *
 * `LimitsSection` builds its rows from the encrypted policy store and the usage ledger on
 * the ambient `Context`, so it is not composable in a JVM test without seeding a signed
 * policy and a ledger. What the screen owns is the direction of the number and the fact
 * that it computes the range once from the same row it draws; the row component owns the
 * range the tree actually exposes. The tests below pin both: the component cases render
 * the real composable and assert the merged node's `ProgressBarRangeInfo`, and the last
 * test reads the screen's call sites so a switch to remaining-time, or a second computed
 * range, fails without needing a renderer.
 *
 * Cases: 0% usage, a third used, exactly spent, overspent, a non-positive budget, and a
 * removed app that keeps its sentence but loses the bar, range and description. The
 * description is the real localized string, so it also pins that the announcement carries
 * both concrete values rather than a bare fraction.
 *
 * No sleeps and no order-dependent assertions: each case sets its own content and waits
 * for idle.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w600dp-h960dp-mdpi")
class LimitsSectionSemanticsTest {
    @get:Rule
    val compose = createComposeRule()

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private fun row(
        usedSeconds: Int,
        budgetSeconds: Int,
        installed: Boolean = true,
    ): LimitRow =
        LimitRow(
            packageName = "com.example.app",
            label = "Example",
            budgetSeconds = budgetSeconds,
            usedSeconds = usedSeconds,
            isInstalled = installed,
        )

    private fun description(
        usedSeconds: Int,
        budgetSeconds: Int,
    ): String = context.getString(R.string.limits_progress_description, usedSeconds, budgetSeconds)

    private fun show(
        row: LimitRow,
        announced: Boolean = true,
    ) {
        compose.setContent {
            PhoneDiaryTheme {
                PdLimitProgressRow(
                    sentence = LimitsSummary.sentence(row),
                    fraction =
                        if (announced) {
                            LimitsSummary.progressFraction(
                                row.usedSeconds.toFloat(),
                                row.budgetSeconds.toFloat(),
                            )
                        } else {
                            0f
                        },
                    announced = if (announced && row.isInstalled) LimitsSummary.progress(row) else null,
                    contentDescription =
                        if (announced && row.isInstalled) {
                            description(row.usedSeconds, row.budgetSeconds)
                        } else {
                            null
                        },
                )
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun `zero usage reports zero of one and the concrete used and limit values`() {
        val row = row(usedSeconds = 0, budgetSeconds = 1_800)

        show(row)

        compose
            .onNodeWithContentDescription(description(0, 1_800))
            .assertRangeInfoEquals(ProgressBarRangeInfo(0f, 0f..1f, 0))
    }

    @Test
    fun `a third used reports a third of the range`() {
        val row = row(usedSeconds = 600, budgetSeconds = 1_800)

        show(row)

        compose
            .onNodeWithContentDescription(description(600, 1_800))
            .assertRangeInfoEquals(ProgressBarRangeInfo(600f / 1_800f, 0f..1f, 0))
    }

    @Test
    fun `a spent budget clamps the range to one`() {
        val row = row(usedSeconds = 1_800, budgetSeconds = 1_800)

        show(row)

        compose
            .onNodeWithContentDescription(description(1_800, 1_800))
            .assertRangeInfoEquals(ProgressBarRangeInfo(1f, 0f..1f, 0))
    }

    @Test
    fun `overspending clamps to one instead of drawing past the end`() {
        val row = row(usedSeconds = 5_000, budgetSeconds = 1_800)

        show(row)

        compose
            .onNodeWithContentDescription(description(5_000, 1_800))
            .assertRangeInfoEquals(ProgressBarRangeInfo(1f, 0f..1f, 0))
    }

    @Test
    fun `a zero budget is zero progress and does not crash`() {
        val row = row(usedSeconds = 600, budgetSeconds = 0)

        assertEquals("a zero limit has no fraction", 0f, row.usedFraction, 0f)
        assertEquals(0f, LimitsSummary.progress(row).current, 0f)

        show(row)

        compose
            .onNodeWithContentDescription(description(600, 0))
            .assertRangeInfoEquals(ProgressBarRangeInfo(0f, 0f..1f, 0))
    }

    @Test
    fun `a negative budget is zero progress and does not crash`() {
        val row = row(usedSeconds = 600, budgetSeconds = -60)

        assertEquals("a negative limit has no fraction", 0f, row.usedFraction, 0f)
        assertEquals(0f, LimitsSummary.progress(row).current, 0f)

        show(row)

        compose
            .onNodeWithContentDescription(description(600, -60))
            .assertRangeInfoEquals(ProgressBarRangeInfo(0f, 0f..1f, 0))
    }

    @Test
    fun `a removed app keeps its sentence and loses its bar range and description`() {
        val row = row(usedSeconds = 600, budgetSeconds = 1_800, installed = false)

        show(row, announced = false)

        compose.onNodeWithText("This limit no longer applies — the app was removed").assertExists()
        compose.onNodeWithContentDescription(description(600, 1_800)).assertDoesNotExist()
    }

    @Test
    fun `the limits screen drives the row with used over budget and the same computed range`() {
        val screen = mainSource("java/com/jeffers/phonediary/guard/LimitsSection.kt")
        val row =
            functionBody(
                mainSource("java/com/jeffers/phonediary/ui/PhoneDiaryComponents.kt"),
                "fun PdLimitProgressRow(",
            )

        assertTrue(
            "the bar must measure used, not remaining, or it will sit opposite the sentence",
            screen.contains("fraction = row.usedFraction"),
        )
        assertTrue(
            "the announced range must be computed from the same row the bar draws",
            screen.contains("announced = if (row.isInstalled) LimitsSummary.progress(row) else null"),
        )
        assertTrue(
            "the description must carry both concrete values, not a bare fraction",
            screen.contains("R.string.limits_progress_description") &&
                screen.contains("row.usedSeconds") &&
                screen.contains("row.budgetSeconds"),
        )
        assertTrue(
            "the component must merge the row into one TalkBack stop",
            row.contains("mergeDescendants = true"),
        )
        assertTrue(
            "the component must attach the range it was handed",
            row.contains("progressBarRangeInfo = range"),
        )
        assertFalse(
            "the component must not compute a second range",
            Regex("""ProgressBarRangeInfo\s*\(""").containsMatchIn(row),
        )
    }
}
