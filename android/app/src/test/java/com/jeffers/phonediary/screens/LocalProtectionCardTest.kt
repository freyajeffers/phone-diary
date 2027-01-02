package com.jeffers.phonediary.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.ui.AppSurface
import com.jeffers.phonediary.ui.LocalMotionScale
import com.jeffers.phonediary.ui.LocalReducedMotion
import com.jeffers.phonediary.ui.PhoneDiaryTheme
import com.jeffers.phonediary.ui.PhoneDiaryThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LocalProtectionCardTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `onboarding and settings both render the collapsible local protection card`() {
        val onboarding =
            functionBody(
                codeOnly(mainSource("java/com/jeffers/phonediary/screens/OnboardingScreen.kt")),
                "fun OnboardingScreen(",
            )
        val settings =
            functionBody(
                codeOnly(mainSource("java/com/jeffers/phonediary/screens/PairedSettingsTab.kt")),
                "internal fun PairedSettingsTab(",
            )
        val card = codeOnly(mainSource("java/com/jeffers/phonediary/screens/LocalProtectionCard.kt"))

        assertTrue("OnboardingScreen must render LocalProtectionCard", onboarding.contains("LocalProtectionCard("))
        assertTrue("PairedSettingsTab must render LocalProtectionCard", settings.contains("LocalProtectionCard("))
        assertTrue("LocalProtectionCard must default to collapsed", card.contains("initiallyExpanded: Boolean = false"))
        assertTrue("LocalProtectionCard must use PdCard", card.contains("PdCard("))
        assertTrue("LocalProtectionCard must use BulletLine", card.contains("BulletLine("))
        assertTrue("LocalProtectionCard must use TextAction for touch floor", card.contains("TextAction("))
        assertTrue("LocalProtectionCard must announce expanded state", card.contains("stateDescription ="))
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun `card starts collapsed and expands on one tap with all local defenses and proof guidance`() {
        compose.setContent {
            PhoneDiaryTheme(PhoneDiaryThemeMode.Light) {
                AppSurface {
                    Column(
                        modifier =
                            Modifier
                                .verticalScroll(rememberScrollState())
                                .padding(16.dp),
                    ) {
                        LocalProtectionCard()
                    }
                }
            }
        }

        compose.onNodeWithText(LOCAL_PROTECTION_TITLE).assertIsDisplayed()
        compose.onNodeWithText(LOCAL_PROTECTION_SUMMARY).assertIsDisplayed()
        compose.onNodeWithText(LOCAL_PROTECTION_SHOW_LABEL).assertIsDisplayed()
        assertEquals(
            "Collapsed",
            compose
                .onNodeWithText(LOCAL_PROTECTION_SHOW_LABEL)
                .fetchSemanticsNode()
                .config[SemanticsProperties.StateDescription],
        )
        compose.onNodeWithText(LOCAL_PROTECTION_PROOF_GUIDANCE).assertDoesNotExist()
        assertNoHorizontalOverflow("collapsed-100%")

        compose.onNodeWithText(LOCAL_PROTECTION_SHOW_LABEL).performClick()
        compose.waitForIdle()

        compose.onNodeWithText(LOCAL_PROTECTION_HIDE_LABEL).assertIsDisplayed()
        assertEquals(
            "Expanded",
            compose
                .onNodeWithText(LOCAL_PROTECTION_HIDE_LABEL)
                .fetchSemanticsNode()
                .config[SemanticsProperties.StateDescription],
        )
        compose.onNodeWithText("SQLCipher", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("secure delete", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("StrongBox", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(".pdb", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("HTTPS", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("system certificates", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Android blocks screenshots", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Recorded tab", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Save my proof", substring = true).performScrollTo().assertIsDisplayed()
        assertNoHorizontalOverflow("expanded-100%")

        compose.onNodeWithText(LOCAL_PROTECTION_HIDE_LABEL).performScrollTo().performClick()
        compose.waitForIdle()

        compose.onNodeWithText(LOCAL_PROTECTION_SHOW_LABEL).assertIsDisplayed()
        compose.onNodeWithText(LOCAL_PROTECTION_PROOF_GUIDANCE).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun `card stays within 320dp width at 200 percent font scale`() {
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2f)) {
                PhoneDiaryTheme(PhoneDiaryThemeMode.Light) {
                    AppSurface {
                        CompositionLocalProvider(
                            LocalReducedMotion provides true,
                            LocalMotionScale provides 0f,
                        ) {
                            LocalProtectionCard(modifier = Modifier.padding(16.dp))
                        }
                    }
                }
            }
        }

        compose.waitForIdle()
        assertNoHorizontalOverflow("collapsed-200%")

        compose.onNodeWithText(LOCAL_PROTECTION_SHOW_LABEL).performClick()
        compose.waitForIdle()
        assertNoHorizontalOverflow("expanded-200%")
    }

    private fun assertNoHorizontalOverflow(label: String) {
        val root = compose.onRoot().fetchSemanticsNode()
        val window = root.size.width.toFloat()
        var worst = 0f
        var culprit = ""

        fun walk(node: SemanticsNode) {
            node.children.forEach { child ->
                val bounds = child.boundsInRoot
                val overhang = bounds.right - window
                if (overhang > worst) {
                    worst = overhang
                    culprit = "${child.config} at $bounds"
                }
                walk(child)
            }
        }
        walk(root)
        assertTrue(
            "at $label a node is ${worst.toInt()}px past the ${window.toInt()}px window: $culprit",
            worst <= 0.5f,
        )
    }
}
