package com.jeffers.phonediary.screens

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.data.PairingAttempt
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.stringResources
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The re-pair screen's Cancel control, in the two forms this repository can check without a
 * Compose test runtime: the decision as plain Kotlin ([PairingRun] over [PairingAttempt]),
 * and the screen's structure read out of its own source.
 *
 * What it cannot prove is how TalkBack sounds on a handset. It proves the button exists, is
 * drawn only while an attempt is in flight, is enabled only while a cancel would still be
 * honoured, carries a spoken label, and that the working state announces it can be
 * cancelled -- none of which a later edit can drop without a failing test.
 */
class RePairCancelContractTest {
    private val actions = mainSource("java/com/jeffers/phonediary/screens/PairingActions.kt")
    private val screen = mainSource("java/com/jeffers/phonediary/screens/OnboardingScreen.kt")

    /** A function's body, comments stripped, so the assertions are about code. */
    private fun bodyOf(
        source: String,
        signature: String,
    ): String = codeOnly(functionBody(source, signature))

    @Test
    fun `the cancel button exists, only while working, and is enabled only while it can cancel`() {
        val body = bodyOf(actions, "internal fun PairingActions(")

        assertTrue("the re-pair screen must offer a Cancel control", body.contains("label = \"Cancel\""))
        assertTrue(
            "it belongs to an attempt in flight, not to an idle screen",
            body.contains("if (state is PairState.Working) {"),
        )
        assertTrue(
            "it must be disabled once the save has begun, because the cancel would be a lie",
            body.contains("enabled = active?.canCancel ?: false"),
        )
        assertTrue(
            "pressing it goes through the run, which is the only thing that decides",
            body.contains("if (active?.cancel() == CancelOutcome.Stopped)"),
        )
        assertTrue(
            "a stopped attempt returns the screen to a state the person can retry from",
            body.contains("onState(PairState.Cancelled)"),
        )
    }

    @Test
    fun `the cancel button is the kit's control with a spoken label and the touch floor`() {
        val body = bodyOf(actions, "internal fun PairingActions(")

        assertTrue("a kit control, not a bare Button", body.contains("PdSecondaryButton("))
        val strings = stringResources()
        assertTrue(
            "a screen reader hears what Cancel does, not just the word",
            body.contains("R.string.pairing_cancel_description") &&
                body.contains("contentDescription = cancelDescription") &&
                strings.contains("Cancel this attempt. Nothing on this phone changes."),
        )
        // The floor is the kit's: PdSecondaryButton applies minimumTouchTarget() itself, and
        // `every component a finger presses carries the floor` in PhoneDiaryComponentsTest
        // holds that button to it. What matters here is that the screen uses that button
        // rather than a text link, whose target is only as tall as its label.
        assertFalse(
            "a TextAction is too small to be the way out of a long attempt",
            body.contains("TextAction(label = \"Cancel\""),
        )
    }

    @Test
    fun `the working state announces that it can be cancelled`() {
        val message = bodyOf(screen, "private fun PairStateMessage(")
        val strings = stringResources()

        assertTrue(
            "the busy line must say a cancel is possible",
            message.contains("R.string.onboarding_state_working") &&
                strings.contains("Working. This can be cancelled."),
        )
        assertTrue(
            "and it must be a live region, or it arrives silently",
            message.contains("liveRegion = LiveRegionMode.Polite"),
        )
        assertTrue(
            "a cancelled attempt says nothing changed",
            message.contains("R.string.onboarding_state_cancelled") &&
                strings.contains("Cancelled. Nothing on this phone changed"),
        )
    }

    /**
     * The screen and its cancel control are wired together: the button is drawn from the
     * screen's own state, and the latch it cancels is the one the work was given.
     */
    @Test
    fun `the screen hands the pairing action its live attempt rather than a copy`() {
        val body = bodyOf(screen, "fun OnboardingScreen(")

        assertTrue("the screen draws the pairing controls", body.contains("PairingActions("))
        assertTrue(
            "the run is remembered across recompositions, so a cancel acts on the real attempt",
            body.contains("val run = remember { PairingRun.holder(scope) }"),
        )
        assertTrue(
            "and the button's state is the screen's, so the cancel control cannot drift from it",
            body.contains("state = state,"),
        )
    }

    // ------------------------------------------------------------ the race rule itself

    /**
     * `start` launches the work on the scope, so the assertions about what the run has
     * already recorded have to wait for it. `Unconfined` runs the launched body eagerly up
     * to its first suspension, which is where `work` records the latch -- but `cancel()`
     * cancels the job, and a cancelled job's continuation is resumed with the cancellation,
     * so the body may never record it. The latch is therefore read through what the run was
     * given, which is deterministic: `run.cancel()` answering `Stopped` proves the work
     * holds a latch that was not yet spent.
     */
    @Test
    fun `a cancel is honoured before the commit and refused after it`() =
        runBlocking(Dispatchers.Unconfined) {
            val holder = PairingRun.holder(this)
            holder.start(work = { awaitCancellation() }) {}

            val run = holder.active!!
            assertTrue("nothing has been spent yet", run.canCancel)
            assertEquals(CancelOutcome.Stopped, run.cancel())
            assertFalse("a stopped run cannot be cancelled twice", run.canCancel)
            assertNull("and it is no longer the attempt in flight", holder.active)

            val committed = PairingAttempt()
            assertTrue(committed.beginCommit())
            val afterSave = PairingRun(committed, Job())
            assertFalse("the button must be disabled from here on", afterSave.canCancel)
            assertEquals(
                "and a late press is ignored rather than abandoning the save",
                CancelOutcome.Ignored,
                afterSave.cancel(),
            )
        }

    @Test
    fun `a cancelled attempt reports no result, so the cancel message is not overwritten`() =
        runBlocking {
            val holder = PairingRun.holder(this)
            val results = mutableListOf<Result<String>>()
            holder.start(
                work = {
                    // Suspends forever, as a network call would: only the cancel ends it.
                    awaitCancellation()
                },
                onResult = { results += it },
            )

            assertEquals(CancelOutcome.Stopped, holder.active!!.cancel())
            coroutineContext[Job]?.children?.forEach { it.join() }

            assertTrue("a cancelled attempt must not deliver a failure the screen would show", results.isEmpty())
            assertNull(holder.active)
        }
}
