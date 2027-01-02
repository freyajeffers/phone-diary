package com.jeffers.phonediary.guard

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.ui.PhoneDiaryTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Rendered coverage for the block screen's hoisted four-parameter surface.
 *
 * The source contracts hold structure and the pure tests hold the state machine. These tests
 * exercise the actual Compose tree so every ask state has a visible banner/control path and all
 * five resource-backed reason presets remain selectable through the screen's callback.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w600dp-h960dp-mdpi")
class BlockScreenComposeTest {
    @get:Rule
    val compose = createComposeRule()

    private val baseState =
        BlockScreenState(
            packageName = "com.example.browser",
            appLabel = "Browser",
            cause = BlockCause.DAILY_LIMIT,
            budgetSeconds = 1_800,
            usedSeconds = 1_800,
            enrolled = true,
        )

    @Test
    fun `each AskStatus renders its own banner and button path`() {
        val current = mutableStateOf(baseState)
        val cases =
            listOf(
                AskStatus.Idle,
                AskStatus.Sending("sending copy"),
                AskStatus.Sent("sent copy"),
                AskStatus.Approved("approved copy"),
                AskStatus.Denied("denied copy"),
                AskStatus.OfflineError("offline copy", isOffline = true),
            )

        compose.setContent {
            PhoneDiaryTheme {
                BlockScreen(
                    state = current.value,
                    actions = BlockScreenActions(),
                )
            }
        }

        cases.forEach { status ->
            current.value = baseState.withStatus(status)
            compose.waitForIdle()

            val button = BlockRequestUiState(status = status).primaryButtonLabel
            val buttonNode = compose.onNodeWithText(button)
            if (status.canSubmit) {
                buttonNode.assertIsEnabled()
            } else {
                buttonNode.assertIsNotEnabled()
            }

            if (status == AskStatus.Idle) {
                compose.onNodeWithText("How much time do you need?").assertExists()
                compose.onNodeWithText("15 min").assertExists()
                compose.onNodeWithText("Why do you need more time? (optional)").assertExists()
                compose.onNodeWithText(reasonLabels().first()).assertExists()
            } else {
                compose
                    .onNodeWithContentDescription("${status.statusPrefix}: ${status.statusMessage}")
                    .assertExists()
                if (status.canSubmit) {
                    compose.onNodeWithText("15 min").assertExists()
                    compose.onNodeWithText(reasonLabels().first()).assertExists()
                } else {
                    compose.onAllNodesWithText("15 min").assertCountEquals(0)
                    compose.onAllNodesWithText(reasonLabels().first()).assertCountEquals(0)
                }
            }

            if (status is AskStatus.Sent) {
                compose.onNodeWithText("Check now").assertIsEnabled()
            } else {
                compose.onAllNodesWithText("Check now").assertCountEquals(0)
            }
        }
    }

    @Test
    fun `duration presets update the selected chip and primary button label`() {
        val current = mutableStateOf(baseState)
        var lastMinutes = 15

        compose.setContent {
            PhoneDiaryTheme {
                BlockScreen(
                    state = current.value,
                    actions =
                        BlockScreenActions(
                            onSelectMinutes = { minutes ->
                                lastMinutes = minutes
                                current.value = current.value.withMinutes(minutes)
                            },
                        ),
                )
            }
        }

        compose.onNodeWithText("15 min").assertIsSelected()
        compose.onNodeWithText("30 min").assertIsNotSelected()
        compose.onNodeWithText("60 min").assertIsNotSelected()
        compose.onNodeWithText("Ask for 15 more minutes").assertExists()

        compose.onNodeWithText("30 min").performClick()
        compose.waitForIdle()
        assertEquals(30, lastMinutes)
        compose.onNodeWithText("30 min").assertIsSelected()
        compose.onNodeWithText("15 min").assertIsNotSelected()
        compose.onNodeWithText("Ask for 30 more minutes").assertExists()

        compose.onNodeWithText("60 min").performClick()
        compose.waitForIdle()
        assertEquals(60, lastMinutes)
        compose.onNodeWithText("60 min").assertIsSelected()
        compose.onNodeWithText("30 min").assertIsNotSelected()
        compose.onNodeWithText("Ask for 60 more minutes").assertExists()
    }

    @Test
    fun `check now button fires callback and disables while checking approval`() {
        val current = mutableStateOf(baseState.withStatus(AskStatus.Sent("Waiting on parent.")))
        var checkCount = 0

        compose.setContent {
            PhoneDiaryTheme {
                BlockScreen(
                    state = current.value,
                    actions =
                        BlockScreenActions(
                            onCheckApproval = {
                                checkCount++
                                current.value = current.value.withCheckingApproval(true)
                            },
                        ),
                )
            }
        }

        compose.onNodeWithText("Check now").assertIsEnabled().performClick()
        compose.waitForIdle()
        assertEquals(1, checkCount)
        compose.onNodeWithText("Checking…").assertIsNotEnabled()

        current.value = current.value.withCheckingApproval(false)
        compose.waitForIdle()
        compose.onNodeWithText("Check now").assertIsEnabled()
    }

    @Test
    fun `each reason preset is a real selectable chip and forwards its id`() {
        val current = mutableStateOf(baseState)
        var lastSelection: Int? = null

        compose.setContent {
            PhoneDiaryTheme {
                BlockScreen(
                    state = current.value,
                    actions =
                        BlockScreenActions(
                            onSelectReason = { reason ->
                                lastSelection = reason
                                current.value = current.value.withReason(reason)
                            },
                        ),
                )
            }
        }

        val reasons = BlockRequestReasons.presets
        val labels = reasonLabels()
        assertEquals("the UI test follows the complete preset list", reasons.size, labels.size)
        assertEquals("the screen renders all five presets", 5, reasons.size)

        labels.forEach { label ->
            compose.onAllNodesWithText(label).assertCountEquals(1)
        }

        reasons.forEachIndexed { index, reason ->
            compose.onNodeWithText(labels[index]).performClick()
            compose.waitForIdle()

            assertEquals("the selected chip reaches the hoisted callback", reason, lastSelection)
            compose.onNodeWithText(labels[index]).assertIsSelected()
            labels
                .filterIndexed { otherIndex, _ -> otherIndex != index }
                .forEach { label -> compose.onNodeWithText(label).assertIsNotSelected() }
        }
    }

    @Test
    fun `all four causes render their summary and daily limits and always-blocked offer an ask`() {
        val current = mutableStateOf(baseState)

        compose.setContent {
            PhoneDiaryTheme {
                BlockScreen(
                    state = current.value,
                    actions = BlockScreenActions(),
                )
            }
        }

        BlockCause.entries.forEach { cause ->
            val state =
                baseState.copy(
                    cause = cause,
                    budgetSeconds = if (cause == BlockCause.DAILY_LIMIT) 1_800 else 0,
                    usedSeconds = if (cause == BlockCause.DAILY_LIMIT) 1_800 else 0,
                )
            current.value = state
            compose.waitForIdle()

            compose.onNodeWithText(cause.badgeLabel).assertExists()
            compose.onNodeWithText(headlineFor(state)).assertExists()
            if (cause.allowsTimeRequest) {
                compose.onNodeWithText("Ask for 15 more minutes").assertExists()
            } else {
                compose.onAllNodesWithText("Ask for 15 more minutes").assertCountEquals(0)
            }
        }
    }

    private fun reasonLabels(): List<String> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return BlockRequestReasons.presets.map(context.resources::getString)
    }
}
