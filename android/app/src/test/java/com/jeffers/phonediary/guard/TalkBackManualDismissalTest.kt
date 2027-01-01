package com.jeffers.phonediary.guard

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.accessibility.AccessibilityManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.ui.PhoneDiaryTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

/**
 * Verifies WCAG 2.2 SC 2.2.1 conditional dismissal behavior in [BlockActivity] and
 * [BreakGlassEntry] / [BreakGlassFooter]:
 * - When a screen reader (touch exploration or spoken feedback) is active, confirmation screens
 *   stay open with an explicit Continue button instead of auto-dismissing after 1.2s.
 * - When no screen reader is active, both flows preserve the 1,200 ms auto-dismiss timer.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-mdpi", application = MatrixTestApplication::class)
class TalkBackManualDismissalTest {
    @get:Rule
    val compose = createComposeRule()

    private var controller: ActivityController<BlockActivity>? = null
    private val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun tearDown() {
        runCatching { controller?.close() }
        testScope.cancel()
        setScreenReaderState(enabled = false, touchExploration = false, spokenServices = emptyList())
    }

    private fun setScreenReaderState(
        enabled: Boolean,
        touchExploration: Boolean,
        spokenServices: List<AccessibilityServiceInfo> = emptyList(),
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(AccessibilityManager::class.java)
        val shadow = shadowOf(manager)
        shadow.setEnabled(enabled)
        shadow.setTouchExplorationEnabled(touchExploration)
        shadow.setEnabledAccessibilityServiceList(spokenServices)
    }

    private fun launchBlockActivity(stillBlocked: () -> Boolean): BlockActivity {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val intent =
            Intent(context, BlockActivity::class.java).apply {
                putExtra(BlockActivity.EXTRA_PACKAGE, "com.example.browser")
                putExtra(BlockActivity.EXTRA_BUDGET_SECONDS, 1800)
                putExtra(BlockActivity.EXTRA_USED_SECONDS, 1800)
                putExtra(BlockActivity.EXTRA_BLOCK_CAUSE, BlockCause.DAILY_LIMIT.wireValue)
            }
        val built = Robolectric.buildActivity(BlockActivity::class.java, intent)
        controller = built
        val activity = built.get()
        activity.pairedOverride = true
        activity.askRequest = { _, _, _ -> Result.success(Unit) }
        activity.stillBlockedOverride = { _, _ -> stillBlocked() }
        built.setup()
        return activity
    }

    private fun awaitCondition(
        timeoutMs: Long = 5_000L,
        predicate: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return
            Thread.sleep(10)
        }
        error("Condition was not satisfied within ${timeoutMs}ms")
    }

    @Test
    fun `isScreenReaderActive detects touch exploration and spoken feedback`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        setScreenReaderState(enabled = false, touchExploration = false)
        assertFalse(isScreenReaderActive(context))

        setScreenReaderState(enabled = true, touchExploration = true)
        assertTrue(isScreenReaderActive(context))

        val spoken = AccessibilityServiceInfo().apply { feedbackType = AccessibilityServiceInfo.FEEDBACK_SPOKEN }
        setScreenReaderState(enabled = true, touchExploration = false, spokenServices = listOf(spoken))
        assertTrue(isScreenReaderActive(context))
    }

    @Test
    fun `BlockActivity stays open with manual dismissal when TalkBack is enabled`() {
        setScreenReaderState(enabled = true, touchExploration = true)
        var blocked = true
        val activity = launchBlockActivity { blocked }

        activity.submitAskForTest()
        awaitCondition { activity.currentState.request.status is AskStatus.Sent }

        blocked = false
        activity.triggerReleaseCheckForTest()
        awaitCondition { activity.currentState.request.status is AskStatus.Approved }

        // Advance well past 1,200 ms: screen must stay open for TalkBack users.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(3_000L))
        assertTrue(activity.isAwaitingApprovedDismiss)
        assertFalse("BlockActivity must not auto-finish while TalkBack is active", activity.isFinishing)

        // A subsequent recheck must also not close the screen before Continue is pressed.
        activity.triggerReleaseCheckForTest()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500L))
        assertFalse("Recheck must keep BlockActivity open until user activates Continue", activity.isFinishing)
    }

    @Test
    fun `BlockActivity auto-dismisses after 1200 ms when TalkBack is disabled`() {
        setScreenReaderState(enabled = false, touchExploration = false)
        var blocked = true
        val activity = launchBlockActivity { blocked }

        activity.submitAskForTest()
        awaitCondition { activity.currentState.request.status is AskStatus.Sent }

        blocked = false
        activity.triggerReleaseCheckForTest()
        awaitCondition { activity.currentState.request.status is AskStatus.Approved }

        assertFalse(activity.isAwaitingApprovedDismiss)
        assertFalse("BlockActivity must wait for the 1,200 ms beat before finishing", activity.isFinishing)

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_500L))
        awaitCondition(timeoutMs = 3_000L) { activity.isFinishing }
        assertTrue(activity.isFinishing)
    }

    @Test
    fun `BreakGlassFooter holds open with Continue button when TalkBack is enabled`() {
        setScreenReaderState(enabled = true, touchExploration = true)
        val context = ApplicationProvider.getApplicationContext<Context>()
        var redeemedCalled = false
        val entry =
            BreakGlassEntry(context, testScope) { redeemedCalled = true }.apply {
                attemptOverride = { _, _ -> true to "30 extra minutes added. This screen will close." }
            }

        compose.setContent {
            PhoneDiaryTheme {
                BreakGlassFooter(entry = entry) { entry.redeem("com.example.browser") }
            }
        }

        entry.onCodeChange("12345678")
        entry.redeem("com.example.browser")
        awaitCondition { entry.awaitingManualDismiss }
        compose.waitForIdle()

        assertFalse("BreakGlassEntry must not auto-dismiss while TalkBack is active", redeemedCalled)
        compose.onNodeWithText("30 extra minutes added. This screen will close.").assertIsDisplayed()
        compose.onNodeWithText("Continue").assertIsDisplayed().performClick()
        compose.waitForIdle()

        assertTrue("Activating Continue must invoke onRedeemed", redeemedCalled)
    }

    @Test
    fun `BreakGlassEntry auto-dismisses after 1200 ms when TalkBack is disabled`() {
        setScreenReaderState(enabled = false, touchExploration = false)
        val context = ApplicationProvider.getApplicationContext<Context>()
        var redeemedCalled = false
        val entry =
            BreakGlassEntry(context, testScope) { redeemedCalled = true }.apply {
                attemptOverride = { _, _ -> true to "This app is open again." }
            }

        entry.onCodeChange("12345678")
        entry.redeem("com.example.browser")

        awaitCondition { entry.message == "This app is open again." }
        assertFalse(entry.awaitingManualDismiss)
        assertFalse("BreakGlassEntry must not dismiss immediately before 1,200 ms", redeemedCalled)

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_500L))
        awaitCondition(timeoutMs = 3_000L) { redeemedCalled }
        assertTrue(redeemedCalled)
    }
}
