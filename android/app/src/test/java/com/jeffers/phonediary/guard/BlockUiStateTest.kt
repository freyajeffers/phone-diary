package com.jeffers.phonediary.guard

import com.jeffers.phonediary.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.util.Locale

/**
 * The block screen is quoted back to a parent, so its sentences are the product. These
 * read exactly what the child reads — the pause end time, the chips and the line under the
 * ask button included — without a device.
 */
class BlockUiStateTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val locale = Locale.US

    /** 2026-12-06 15:15 in Pacific. */
    private val pauseEndsAtMillis = 1796598900000L

    private fun state(
        request: BlockRequest =
            BlockRequest(
                packageName = "com.example.youtube",
                budgetSeconds = 60,
                usedSeconds = 60,
            ),
        reason: Int? = null,
        status: AskStatus = AskStatus.Idle,
        enrolled: Boolean = true,
    ) = blockUiState(
        session = BlockSession(request = request, reason = reason, status = status),
        appLabel = "YouTube",
        enrolled = enrolled,
        zone = zone,
        locale = locale,
    )

    @Test
    fun `the title names the app`() {
        assertEquals("Time's up for YouTube", state(BlockRequest(packageName = "x")).title)
    }

    @Test
    fun `a spent limit names the limit and the usage`() {
        val ui = state(BlockRequest(packageName = "x", budgetSeconds = 3600, usedSeconds = 3600))

        assertEquals(
            "The limit for today was 60 minutes, and you have used 60 minutes.",
            ui.summary,
        )
        assertEquals(
            "A parent can change this in the family portal. Emergency calls always work.",
            ui.footnote,
        )
    }

    @Test
    fun `a grant says where the extra minutes came from`() {
        // A one-minute limit plus a fifteen-minute grant: the screen must not read "16
        // minutes" with no explanation of the fifteen.
        val ui =
            state(
                BlockRequest(
                    packageName = "x",
                    budgetSeconds = 960,
                    usedSeconds = 960,
                    grantedSeconds = 900,
                ),
            )

        assertEquals(
            "The limit for today was 16 minutes, including 15 minutes a parent added, " +
                "and you have used 16 minutes.",
            ui.summary,
        )
    }

    @Test
    fun `a partial minute of usage reads as one, not zero`() {
        val ui = state(BlockRequest(packageName = "x", budgetSeconds = 3600, usedSeconds = 30))

        assertTrue(ui.summary, ui.summary.contains("you have used 1 minute"))
        assertFalse(ui.summary, ui.summary.contains("you have used 0 minutes"))
    }

    @Test
    fun `an app with no budget says so instead of quoting zero minutes`() {
        assertEquals(
            "This app is not available today.",
            state(BlockRequest(packageName = "x")).summary,
        )
    }

    @Test
    fun `a pause names the local hour it ends`() {
        val ui =
            state(
                BlockRequest(
                    packageName = "x",
                    paused = true,
                    pausedUntilMillis = pauseEndsAtMillis,
                ),
            )

        assertEquals("A parent has paused this app until 3:15 PM.", ui.summary)
        assertEquals(
            "It comes back on its own at 3:15 PM. Emergency calls always work.",
            ui.footnote,
        )
        assertFalse(ui.canAsk)
    }

    @Test
    fun `a pause without a carried deadline keeps the vaguer sentence`() {
        val ui = state(BlockRequest(packageName = "x", paused = true))

        assertEquals("A parent has paused this app for now.", ui.summary)
        assertEquals(
            "It will come back when they unpause it. Emergency calls always work.",
            ui.footnote,
        )
    }

    @Test
    fun `the ask section carries the five chips and the one that was chosen`() {
        val ui = state(reason = R.string.block_reason_homework)

        assertTrue(ui.canAsk)
        assertTrue(ui.askEnabled)
        assertEquals(BlockRequestReasons.presets, ui.reasons)
        assertEquals(R.string.block_reason_homework, ui.selectedReason)
        assertNull("nothing has been asked yet", ui.askSentence)
    }

    @Test
    fun `an unpaired phone is not offered an ask, because it has no one to ask`() {
        val ui = state(enrolled = false)

        assertFalse(ui.canAsk)
        assertFalse(ui.askEnabled)
        assertEquals("the chips stay in the value; the screen hides them", 5, ui.reasons.size)
    }

    @Test
    fun `a paused app is not offered an ask, because a parent already answered`() {
        val ui = state(BlockRequest(packageName = "x", paused = true))

        assertFalse(ui.canAsk)
        assertFalse(ui.askEnabled)
    }

    @Test
    fun `a block that names no app is not offered an ask`() {
        val ui = state(BlockRequest())

        assertFalse("asking about no app cannot be answered", ui.canAsk)
        assertFalse(ui.askEnabled)
    }

    @Test
    fun `the button is off while asking or waiting, and back on after a failure`() {
        assertFalse(state(status = AskStatus.Asking("Asking…")).askEnabled)
        assertFalse(state(status = AskStatus.Waiting("Asked.")).askEnabled)
        assertTrue(
            "a failed ask must be retryable",
            state(status = AskStatus.Failed("Nope.")).askEnabled,
        )
    }

    @Test
    fun `the sentence under the button is the status's own words`() {
        assertEquals("Asked.", state(status = AskStatus.Waiting("Asked.")).askSentence)
        assertEquals("Asking…", state(status = AskStatus.Asking("Asking…")).askSentence)
        assertEquals("Nope.", state(status = AskStatus.Failed("Nope.")).askSentence)
        assertNull(state().askSentence)
    }

    @Test
    fun `an unpaired phone cannot try again either`() {
        val ui = state(status = AskStatus.Failed("Nope."), enrolled = false)

        assertFalse("there is still no family to ask", ui.askEnabled)
        assertEquals("Nope.", ui.askSentence)
    }
}
