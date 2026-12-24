package com.jeffers.phonediary.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * W10-02: the card wall is one column on a phone and two on a tablet — measured, not read.
 *
 * The screen-size classes are arithmetic and [WindowSizeTest] holds them. What arithmetic
 * cannot prove is that a `FlowRow` with `maxItemsInEachRow` and weighted children actually
 * lays the second card beside the first: a modifier that resolves against the wrong scope, a
 * `fillMaxWidth` child that takes the whole row, or a `weight` that is ignored all pass the
 * unit test and all produce a phone-shaped column on a tablet.
 *
 * So this renders the wall for real, at both widths, and compares the two cards' bounds:
 * stacked means the left edges agree and the tops differ; paired means the tops agree and
 * the left edges differ. The bounds are the assertion, not a screenshot — a golden would
 * need a reviewer to notice, and this fails on its own.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AdaptiveCardWallTest {
    @get:Rule
    @Suppress("DEPRECATION")
    val compose = createComposeRule()

    @Test
    @Config(qualifiers = "w360dp-h780dp-mdpi")
    fun `a phone stacks the cards`() = assertWallColumns(1)

    @Test
    @Config(qualifiers = "w600dp-h960dp-mdpi")
    fun `a medium window still stacks the cards`() = assertWallColumns(1)

    @Test
    @Config(qualifiers = "w1024dp-h800dp-mdpi")
    fun `a tablet pairs the cards`() = assertWallColumns(2)

    private fun assertWallColumns(columns: Int) {
        compose.setContent {
            PhoneDiaryTheme {
                AppSurface {
                    PdCardColumns(modifier = Modifier.padding(24.dp)) {
                        // `weight(1f)` is the caller's half of the contract: the row decides
                        // how many cards fit, and each card asks for an equal share of it.
                        Card("first", "card-0", Modifier.weight(1f))
                        Card("second", "card-1", Modifier.weight(1f))
                    }
                }
            }
        }
        compose.waitForIdle()

        val first = compose.onNodeWithTag("card-0").fetchSemanticsNode().boundsInRoot
        val second = compose.onNodeWithTag("card-1").fetchSemanticsNode().boundsInRoot

        if (columns == 1) {
            assertEquals("stacked cards share a left edge", first.left, second.left, 0.5f)
            assertTrue("the second card is below the first", second.top > first.bottom - 0.5f)
        } else {
            assertEquals("paired cards share a top edge", first.top, second.top, 0.5f)
            assertTrue("the second card is to the right of the first", second.left > first.right - 0.5f)
            // Half the row each, not one full-width card and one squeezed one.
            assertTrue(
                "the paired cards are the same width (${first.width} vs ${second.width})",
                kotlin.math.abs(first.width - second.width) <= 1f,
            )
        }
    }

    @Composable
    private fun Card(
        text: String,
        tag: String,
        modifier: Modifier = Modifier,
    ) {
        PdCard(modifier = modifier.testTag(tag)) {
            Text(text)
        }
    }
}
