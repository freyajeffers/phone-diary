package com.jeffers.phonediary.guard

import android.app.Application
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.data.OverrideStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Grants the one signature permission [com.jeffers.phonediary.security.SecureWindow] needs.
 */
class MatrixTestApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // SecureWindow asks the window to hide the system's overlay blocks. A Robolectric
        // process has not been granted that signature permission, and a denial in onCreate
        // would fail every test for a reason that has nothing to do with the block screen.
        shadowOf(this).grantPermissions(android.Manifest.permission.HIDE_OVERLAY_WINDOWS)
    }
}

/**
 * The Activity's own block and ask state, driven without a Compose rule.
 *
 * The screen's drawing is covered by `BlockScreenComposeTest` (four causes, six ask states,
 * five reason presets, rendered). What is not covered there is what the Activity does with
 * an intent and with an answer: which block it draws, that a second block resets the chip
 * and the in-flight ask in one step, that a late answer cannot rewrite a newer block, and
 * what status a real transport produces. This drives those through the Activity's own
 * `currentState` and `submitAskForTest()` — the same entry points the composable and the
 * button use — and polls the main looper, so the assertions are the production state, not a
 * re-implementation of it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-mdpi", application = MatrixTestApplication::class)
class BlockActivityStateTest {
    private lateinit var activity: BlockActivity
    private lateinit var controller: ActivityController<BlockActivity>

    private val packageName = "com.example.browser"

    private fun blockIntent(
        cause: BlockCause,
        budgetSeconds: Int = 0,
        usedSeconds: Int = 0,
        windowEndMillis: Long = 0L,
    ): Intent =
        Intent(ApplicationProvider.getApplicationContext(), BlockActivity::class.java).apply {
            putExtra(BlockActivity.EXTRA_PACKAGE, packageName)
            putExtra(BlockActivity.EXTRA_BUDGET_SECONDS, budgetSeconds)
            putExtra(BlockActivity.EXTRA_USED_SECONDS, usedSeconds)
            putExtra(BlockActivity.EXTRA_GRANTED_SECONDS, 0)
            putExtra(BlockActivity.EXTRA_BLOCK_CAUSE, cause.wireValue)
            putExtra(BlockActivity.EXTRA_WINDOW_END_MILLIS, windowEndMillis)
        }

    private fun launch(
        cause: BlockCause,
        budgetSeconds: Int = 0,
        usedSeconds: Int = 0,
        windowEndMillis: Long = 0L,
        paired: Boolean = true,
        ask: (suspend (String, Int, String?) -> Result<Unit>)? = null,
    ) {
        val intent = blockIntent(cause, budgetSeconds, usedSeconds, windowEndMillis)
        controller = Robolectric.buildActivity(BlockActivity::class.java, intent)
        activity = controller.get()
        // Install the doubles before the activity is created, so onCreate draws the block
        // with the pairing and transport the test is exercising.
        activity.pairedOverride = paired
        activity.askRequest = ask
        controller.setup()
    }

    /** `onNewIntent` is protected on the framework class; the Activity's override is what matters. */
    private fun BlockActivity.receiveNewIntent(intent: Intent) {
        val method = BlockActivity::class.java.getDeclaredMethod("onNewIntent", Intent::class.java)
        method.isAccessible = true
        method.invoke(this, intent)
    }

    /** Runs the main looper until [predicate] holds or the timeout expires. */
    private fun awaitStatus(
        timeoutSeconds: Long = 5,
        predicate: (AskStatus) -> Boolean,
    ): AskStatus {
        val deadline = System.currentTimeMillis() + timeoutSeconds * 1000
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            val status = activity.currentState.request.status
            if (predicate(status)) return status
            Thread.sleep(10)
        }
        error("ask status did not reach the expected state within ${timeoutSeconds}s: ${activity.currentState.request.status}")
    }

    private fun idleLoop() {
        repeat(200) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }

    @After
    fun tearDown() {
        OverrideStore(ApplicationProvider.getApplicationContext()).clear(packageName)
        runCatching { controller.close() }
    }

    // ---------------------------------------------------------------- the four causes

    @Test
    fun `the intent draws the daily limit with its numbers`() {
        launch(BlockCause.DAILY_LIMIT, budgetSeconds = 1800, usedSeconds = 1800)

        val state = activity.currentState
        assertEquals(BlockCause.DAILY_LIMIT, state.cause)
        assertEquals(1800, state.budgetSeconds)
        assertEquals(1800, state.usedSeconds)
        assertEquals(packageName, state.appLabel)
        assertTrue(state.canAsk)
        assertEquals(AskStatus.Idle, state.request.status)
        assertNull(state.request.selectedReason)
    }

    @Test
    fun `bedtime and pause carry their window and never offer an ask`() {
        val now = System.currentTimeMillis()
        launch(BlockCause.BEDTIME_DOWNTIME, windowEndMillis = now + 3_600_000L)

        val bedtime = activity.currentState
        assertEquals(BlockCause.BEDTIME_DOWNTIME, bedtime.cause)
        assertTrue(!bedtime.canAsk)
        assertEquals(now + 3_600_000L, bedtime.windowEndMillis)

        activity.receiveNewIntent(blockIntent(BlockCause.PARENT_PAUSE, windowEndMillis = now + 900_000L))
        val pause = activity.currentState
        assertEquals(BlockCause.PARENT_PAUSE, pause.cause)
        assertTrue(!pause.canAsk)
        assertEquals(now + 900_000L, pause.windowEndMillis)
        assertTrue(pause.request.status is AskStatus.Idle)
    }

    @Test
    fun `always blocked has no budget and offers an exception ask`() {
        launch(BlockCause.ALWAYS_BLOCKED)

        val state = activity.currentState
        assertEquals(BlockCause.ALWAYS_BLOCKED, state.cause)
        assertEquals(0, state.budgetSeconds)
        assertTrue(state.canAsk)
    }

    @Test
    fun `selected duration preset is passed to the ask request and Sending message`() {
        val sentMinutes = AtomicInteger(0)
        val release = CountDownLatch(1)
        launch(BlockCause.ALWAYS_BLOCKED, ask = { pkg, minutes, note ->
            assertEquals(packageName, pkg)
            assertNull(note)
            sentMinutes.set(minutes)
            release.await()
            Result.success(Unit)
        })

        activity.selectMinutesForTest(60)
        assertEquals(60, activity.currentState.request.selectedMinutes)

        activity.submitAskForTest()
        val sending = activity.currentState.request.status as AskStatus.Sending
        assertTrue("sending message interpolates selected minutes", sending.statusMessage.contains("60 more minutes"))

        release.countDown()
        awaitStatus { it is AskStatus.Sent }
        assertEquals(60, sentMinutes.get())
    }

    @Test
    fun `manual refresh bypasses 60s throttle, enforces 5s cooldown, and stays Sent when offline`() {
        val now = AtomicLong(100_000L)
        val syncCalls = AtomicInteger(0)
        launch(BlockCause.DAILY_LIMIT, budgetSeconds = 1800, usedSeconds = 1800, ask = { _, _, _ ->
            Result.success(Unit)
        })
        activity.clock = { now.get() }
        activity.syncRunner = {
            syncCalls.incrementAndGet()
            throw IOException("offline")
        }
        activity.verdictFetcher = { throw IOException("offline") }

        activity.submitAskForTest()
        awaitStatus { it is AskStatus.Sent }

        // First manual check runs immediately despite recent resume.
        now.set(110_000L)
        activity.checkApprovalForTest()
        awaitCheckingDone()
        assertEquals(1, syncCalls.get())
        assertTrue("offline refresh keeps Sent visible", activity.currentState.request.status is AskStatus.Sent)
        assertFalse(activity.currentState.request.isCheckingApproval)

        // Second tap within 5-second cooldown is ignored.
        now.set(113_000L)
        activity.checkApprovalForTest()
        idleLoop()
        assertEquals("cooldown blocks taps within 5 seconds", 1, syncCalls.get())

        // Tap after 5-second cooldown runs again.
        now.set(115_000L)
        activity.checkApprovalForTest()
        awaitCheckingDone()
        assertEquals(2, syncCalls.get())
        assertTrue(activity.currentState.request.status is AskStatus.Sent)
    }

    @Test
    fun `manual refresh releases an always-blocked app when an override becomes active`() {
        val now = AtomicLong(200_000L)
        launch(BlockCause.ALWAYS_BLOCKED, ask = { _, _, _ -> Result.success(Unit) })
        activity.clock = { now.get() }
        activity.syncRunner = {
            OverrideStore(ApplicationProvider.getApplicationContext()).allow(packageName, System.currentTimeMillis() + 60_000L)
        }
        activity.verdictFetcher = { "approved" }

        activity.submitAskForTest()
        awaitStatus { it is AskStatus.Sent }

        now.set(210_000L)
        activity.checkApprovalForTest()
        awaitStatus { it is AskStatus.Approved }
        assertTrue(activity.currentState.request.status is AskStatus.Approved)
    }

    private fun awaitCheckingDone(timeoutSeconds: Long = 5) {
        val deadline = System.currentTimeMillis() + timeoutSeconds * 1000
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (!activity.currentState.request.isCheckingApproval) return
            Thread.sleep(10)
        }
        error("isCheckingApproval did not reset within ${timeoutSeconds}s")
    }

    // ---------------------------------------------------------------- the ask, driven

    @Test
    fun `a successful ask moves the activity to Sent`() {
        launch(BlockCause.DAILY_LIMIT, budgetSeconds = 1800, usedSeconds = 1800, ask = { pkg, minutes, note ->
            assertEquals(packageName, pkg)
            assertEquals(15, minutes)
            assertNull(note)
            Result.success(Unit)
        })

        activity.submitAskForTest()

        val status = awaitStatus { it is AskStatus.Sent }
        assertTrue("a sent request is not submittable twice", !status.canSubmit)
        assertTrue(activity.currentState.request.status is AskStatus.Sent)
    }

    @Test
    fun `an offline ask is offline and retryable`() {
        launch(BlockCause.DAILY_LIMIT, budgetSeconds = 1800, usedSeconds = 1800, ask = { _, _, _ ->
            Result.failure(IOException("no route to host"))
        })

        activity.submitAskForTest()

        val status = awaitStatus { it is AskStatus.OfflineError && it.isOffline } as AskStatus.OfflineError
        assertTrue("a transport failure is the offline sentence", status.isOffline)
        assertTrue("a failure is worth another try", status.canSubmit)
    }

    @Test
    fun `a refusal that reached the server is not reported as offline`() {
        launch(BlockCause.DAILY_LIMIT, budgetSeconds = 1800, usedSeconds = 1800, ask = { _, _, _ ->
            Result.failure(IllegalStateException("server said no"))
        })

        activity.submitAskForTest()

        val status = awaitStatus { it is AskStatus.OfflineError && !it.isOffline } as AskStatus.OfflineError
        assertTrue(!status.isOffline)
        assertTrue(status.canSubmit)
    }

    // ---------------------------------------------------------------- replacement and back

    @Test
    fun `a second block resets the ask and the chip in one step`() {
        launch(BlockCause.DAILY_LIMIT, budgetSeconds = 1800, usedSeconds = 1800, ask = { _, _, _ -> Result.success(Unit) })

        activity.submitAskForTest()
        awaitStatus { it is AskStatus.Sent }
        assertTrue(activity.currentState.request.status is AskStatus.Sent)

        activity.receiveNewIntent(blockIntent(BlockCause.DAILY_LIMIT, budgetSeconds = 600, usedSeconds = 600))
        val reset = activity.currentState
        assertEquals(600, reset.budgetSeconds)
        assertEquals(600, reset.usedSeconds)
        assertTrue(reset.request.status is AskStatus.Idle)
        assertNull(reset.request.selectedReason)
    }

    @Test
    fun `a late answer from a replaced block never lands on the new screen`() {
        val release = CountDownLatch(1)
        launch(BlockCause.DAILY_LIMIT, budgetSeconds = 1800, usedSeconds = 1800, ask = { _, _, _ ->
            release.await()
            Result.success(Unit)
        })

        activity.submitAskForTest()
        assertTrue(activity.currentState.request.status is AskStatus.Sending)

        // singleInstance reuses the activity for the next app; a rebuilt activity would get
        // the same effect through onCreate with a fresh state. Either way the old answer is
        // stale by the time it returns.
        activity.receiveNewIntent(blockIntent(BlockCause.BEDTIME_DOWNTIME, windowEndMillis = System.currentTimeMillis() + 600_000L))
        val replaced = activity.currentState
        assertEquals(BlockCause.BEDTIME_DOWNTIME, replaced.cause)
        assertTrue(replaced.request.status is AskStatus.Idle)

        release.countDown()
        idleLoop()

        val after = activity.currentState
        assertEquals(BlockCause.BEDTIME_DOWNTIME, after.cause)
        assertEquals("a superseded request must not write Sent onto the new block", true, after.request.status is AskStatus.Idle)
    }

    @Test
    fun `a rebuilt activity re-reads the block and starts with no ask`() {
        launch(BlockCause.DAILY_LIMIT, budgetSeconds = 1800, usedSeconds = 1800, ask = { _, _, _ -> Result.success(Unit) })

        activity.submitAskForTest()
        awaitStatus { it is AskStatus.Sent }

        // Rotation or process death: the activity is destroyed and rebuilt from the same
        // intent with a fresh state. It must re-read the block and inherit neither the
        // in-flight ask nor its answer.
        controller.recreate()
        activity = controller.get()
        val rebuilt = activity.currentState
        assertEquals(BlockCause.DAILY_LIMIT, rebuilt.cause)
        assertEquals(1800, rebuilt.budgetSeconds)
        assertTrue("a rebuilt screen starts clean", rebuilt.request.status is AskStatus.Idle)
        assertNull(rebuilt.request.selectedReason)
    }

    @Test
    fun `back finishes to the launcher instead of dropping onto the blocked app`() {
        launch(BlockCause.DAILY_LIMIT, budgetSeconds = 600, usedSeconds = 600)

        activity.onBackPressedDispatcher.onBackPressed()

        assertTrue("the screen must be gone, not left standing over a blocked app", activity.isFinishing)
        val started = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_MAIN, started?.action)
        assertTrue(started?.categories?.contains(Intent.CATEGORY_HOME) == true)
    }
}
