package com.jeffers.phonediary.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import com.github.takahirom.roborazzi.captureRoboImage
import com.jeffers.phonediary.screens.PairedNoticeCards
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The extracted paired-notice cards, painted inside the app's edge-to-edge surface.
 *
 * [PairedNoticeCards] is the one part of the paired home that holds its own state (which
 * distributor the child chose) and the one part of the screen that a reader meets before
 * any of the diary content. The visual matrix paints the paired tab strip, not this card,
 * so a change to its callout, its status line or its button would previously have shown up
 * in no image at all. This test renders the real composable — not a stand-in — at a phone
 * width, in the two themes a parent is most likely to be looking at, at 100% and 200% type,
 * and checks the three things that matter: the copy is the promise (wake-ups never carry
 * diary data, polling stays active), the control is the secondary weight and is usable, and
 * nothing extends past the window's right edge.
 *
 * The images are goldens beside the sources, like the matrix's: a changed picture is a
 * review item in the same commit that changed the composable.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PairedNoticeCardsVisualTest {
    @get:Rule
    val compose = createComposeRule()

    private val theme = mutableStateOf(PhoneDiaryThemeMode.Light)
    private val fontScale = mutableStateOf(1f)

    @Test
    @Config(qualifiers = "w360dp-h780dp-mdpi")
    fun `the paired notices render inside the edge-to-edge surface`() {
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(base.density, fontScale.value),
            ) {
                PhoneDiaryTheme(theme.value) {
                    AppSurface {
                        // Same reduced-motion provider the matrix uses, so a golden is the
                        // end state rather than a frame caught mid-animation.
                        CompositionLocalProvider(
                            LocalReducedMotion provides true,
                            LocalMotionScale provides 0f,
                        ) {
                            Column(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .verticalScroll(rememberScrollState())
                                        .padding(PhoneDiarySpacing.Lg),
                            ) {
                                PairedNoticeCards(canChooseDistributor = true)
                            }
                        }
                    }
                }
            }
        }

        val cases =
            listOf(
                Triple("light-font1", PhoneDiaryThemeMode.Light, 1f),
                Triple("dark-font1", PhoneDiaryThemeMode.Dark, 1f),
                Triple("light-font2", PhoneDiaryThemeMode.Light, 2f),
                Triple("dark-font2", PhoneDiaryThemeMode.Dark, 2f),
            )

        for ((name, mode, scale) in cases) {
            theme.value = mode
            fontScale.value = scale
            compose.waitForIdle()
            assertNoticeCopy()
            assertNoHorizontalOverflow(name)
            compose.onRoot().captureRoboImage("src/test/screenshots/paired-notices/$name.png")
        }
    }

    /**
     * The copy a parent is supposed to read, and the control that follows it.
     *
     * Asserting the sentences rather than a pixel keeps the test honest about intent: a
     * golden that is wrong but re-recorded is a silent regression, so the semantics are
     * checked first and the image second.
     */
    private fun assertNoticeCopy() {
        compose
            .onNodeWithText(
                "Optional push wake-ups never contain diary data",
                substring = true,
            ).assertIsDisplayed()
        compose
            .onNodeWithText(
                "Push wake-ups are not configured; polling remains active.",
                substring = true,
            ).assertIsDisplayed()
        compose
            .onNodeWithText("Enable push wake-ups")
            .assertIsDisplayed()
            .assertIsEnabled()
    }

    /**
     * Fails when any node's right edge is past the window's.
     *
     * At 200% type the button label is the long thing here; if it refuses to wrap, the
     * card has a clipped control, which is the defect this test exists to catch.
     */
    private fun assertNoHorizontalOverflow(case: String) {
        val root = compose.onRoot().fetchSemanticsNode()
        val window = root.size.width.toFloat()
        var worst = 0f
        var culprit = ""

        fun walk(node: androidx.compose.ui.semantics.SemanticsNode) {
            node.children.forEach { child ->
                val overhang = child.boundsInRoot.right - window
                if (overhang > worst) {
                    worst = overhang
                    culprit = "$child.config at ${child.boundsInRoot}"
                }
                walk(child)
            }
        }
        walk(root)
        assertTrue(
            "at $case a node is ${worst.toInt()}px past the ${window.toInt()}px window: $culprit",
            worst <= 0.5f,
        )
    }
}
