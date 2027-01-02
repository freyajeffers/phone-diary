package com.jeffers.phonediary.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.moduleResFile
import com.jeffers.phonediary.screens.PairedNoticeCards
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Verifies WCAG 2.2 SC 4.1.3 live-region semantics for the shared `:core-ui` primitives and all
 * seven asynchronous status surfaces across `:app` and `:feature-admin`.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-mdpi")
class LiveRegionAccessibilityTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `PdStatusBadge omits liveRegion by default and sets politeness by tone when announce is true`() {
        val announce = mutableStateOf(false)
        val tone = mutableStateOf(PdBadgeTone.Ok)

        compose.setContent {
            PhoneDiaryTheme {
                PdStatusBadge(
                    label = "Push status",
                    tone = tone.value,
                    announce = announce.value,
                )
            }
        }

        val initialConfig = compose.onNodeWithText("Push status").fetchSemanticsNode().config
        assertFalse(
            "static badge must not carry liveRegion on initial composition",
            initialConfig.contains(SemanticsProperties.LiveRegion),
        )

        announce.value = true
        compose.waitForIdle()
        val politeConfig = compose.onNodeWithText("Push status").fetchSemanticsNode().config
        assertEquals(LiveRegionMode.Polite, politeConfig[SemanticsProperties.LiveRegion])

        tone.value = PdBadgeTone.Bad
        compose.waitForIdle()
        val assertiveConfig = compose.onNodeWithText("Push status").fetchSemanticsNode().config
        assertEquals(LiveRegionMode.Assertive, assertiveConfig[SemanticsProperties.LiveRegion])
    }

    @Test
    fun `PdLiveStatusText applies polite by default and assertive when requested`() {
        compose.setContent {
            PhoneDiaryTheme {
                PdLiveStatusText(text = "Polite update")
                PdLiveStatusText(
                    text = "Assertive refusal",
                    liveRegionMode = LiveRegionMode.Assertive,
                )
            }
        }

        val politeNode = compose.onNodeWithText("Polite update").fetchSemanticsNode()
        assertEquals(LiveRegionMode.Polite, politeNode.config[SemanticsProperties.LiveRegion])

        val assertiveNode = compose.onNodeWithText("Assertive refusal").fetchSemanticsNode()
        assertEquals(LiveRegionMode.Assertive, assertiveNode.config[SemanticsProperties.LiveRegion])
    }

    @Test
    fun `PairedNoticeCards stays silent on initial composition and keeps standing callout quiet`() {
        compose.setContent {
            PhoneDiaryTheme {
                PairedNoticeCards(canChooseDistributor = true)
            }
        }

        val calloutNode =
            compose
                .onNodeWithText("Optional push wake-ups never contain diary data", substring = true)
                .fetchSemanticsNode()
        assertNull(
            "standing explanatory callout must not set liveRegion",
            calloutNode.config.getOrElseNullable(SemanticsProperties.LiveRegion) { null },
        )

        val badgeNode =
            compose
                .onNodeWithText("Push wake-ups are not configured; polling remains active.")
                .fetchSemanticsNode()
        assertNull(
            "initial status badge must stay silent until user initiates distributor selection",
            badgeNode.config.getOrElseNullable(SemanticsProperties.LiveRegion) { null },
        )
    }

    @Test
    fun `all six Compose status surfaces adopt PdLiveStatusText or dynamic PdStatusBadge announce`() {
        val qrScan = codeOnly(mainSource("java/com/jeffers/phonediary/media/QrScanSheet.kt"))
        assertTrue(
            "QrScanSheet refusal must use PdLiveStatusText with Assertive mode",
            qrScan.contains("PdLiveStatusText(") && qrScan.contains("liveRegionMode = LiveRegionMode.Assertive"),
        )

        val syncNow = codeOnly(mainSource("java/com/jeffers/phonediary/screens/SyncNowSection.kt"))
        assertTrue(
            "SyncNowSection check-in receipt must use PdLiveStatusText",
            syncNow.contains("PdLiveStatusText(text = receipt"),
        )

        val auditExport = codeOnly(mainSource("java/com/jeffers/phonediary/screens/DiaryAuditExportSection.kt"))
        assertTrue(
            "DiaryAuditExportSection notice must use PdLiveStatusText",
            auditExport.contains("PdLiveStatusText(text = notice"),
        )

        val selfUpdate =
            functionBody(
                codeOnly(mainSource("java/com/jeffers/phonediary/update/SelfUpdateUi.kt")),
                "private fun StartingUpdateCard(",
            )
        assertTrue(
            "StartingUpdateCard verification progress must use PdLiveStatusText",
            selfUpdate.contains("PdLiveStatusText("),
        )

        val onboarding =
            functionBody(
                codeOnly(mainSource("java/com/jeffers/phonediary/screens/OnboardingScreen.kt")),
                "private fun PairStateMessage(",
            )
        assertEquals(
            "PairState.Done and PairState.Cancelled must both use PdLiveStatusText",
            2,
            Regex("""PdLiveStatusText\(""").findAll(onboarding).count(),
        )

        val pairedNotices = codeOnly(mainSource("java/com/jeffers/phonediary/screens/PairedNoticeCards.kt"))
        assertTrue(
            "PairedNoticeCards must gate PdStatusBadge announce on user action",
            pairedNotices.contains("announce = announceStatus") && pairedNotices.contains("announceStatus = true"),
        )
    }

    @Test
    fun `activity_policy_compliance sets polite accessibilityLiveRegion on dynamic status TextViews`() {
        val layout = moduleResFile("feature-admin", "layout/activity_policy_compliance.xml").readText()
        val graduationBlock = layout.substringAfter("android:id=\"@+id/policy_graduation\"").substringBefore("/>")
        val pairingBlock = layout.substringAfter("android:id=\"@+id/policy_pairing_state\"").substringBefore("/>")

        assertTrue(
            "policy_graduation must set android:accessibilityLiveRegion=\"polite\"",
            graduationBlock.contains("android:accessibilityLiveRegion=\"polite\""),
        )
        assertTrue(
            "policy_pairing_state must set android:accessibilityLiveRegion=\"polite\"",
            pairingBlock.contains("android:accessibilityLiveRegion=\"polite\""),
        )
    }
}
