package com.jeffers.phonediary.guard

import com.jeffers.phonediary.ui.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.util.Locale

/**
 * The block screen's facts and words, without an Android runtime.
 *
 * The screen is quoted back to a parent ("it said the limit was 1 minutes"), so every
 * sentence here is the product. Each of the four causes says something different on
 * purpose: a pause did not spend a budget, bedtime is not a limit, and an always-blocked
 * app never had one — telling a child the wrong one teaches them the screen is decoration.
 */
class BlockScreenStateTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val locale = Locale.US

    /** 2026-12-06 15:15 in Pacific. */
    private val pauseEndsAtMillis = 1796598900000L

    /** 2026-12-07 07:00 in Pacific, the end of a 21:00–07:00 bedtime. */
    private val bedtimeEndsAtMillis = 1796655600000L

    private fun state(
        request: BlockRequest =
            BlockRequest(
                packageName = "com.example.youtube",
                budgetSeconds = 3600,
                usedSeconds = 3600,
            ),
        reason: Int? = null,
        status: AskStatus = AskStatus.Idle,
        enrolled: Boolean = true,
    ): BlockScreenState =
        BlockScreenState()
            .forBlock(request, appLabel = "YouTube", enrolled = enrolled)
            .withReason(reason)
            .withStatus(status)

    // ---------------------------------------------------------------- daily limit

    @Test
    fun `a daily limit names the app, the limit and the usage`() {
        val ui = state()

        assertEquals("Time's up for YouTube", headlineFor(ui))
        assertEquals(
            "The limit for today was 60 minutes, and you have used 60 minutes.",
            bodyCopyFor(ui, ui.windowEndText(zone, locale)),
        )
        assertEquals(
            "A parent can change this in the family portal. Emergency calls always work.",
            footerCopyFor(ui.cause),
        )
        assertNull("a budget has no window to name", ui.windowEndText(zone, locale))
    }

    @Test
    fun `a grant says where the extra minutes came from`() {
        // A one-minute limit plus a fifteen-minute grant: the screen must not read "16
        // minutes" with no explanation of the fifteen.
        val ui =
            state(
                BlockRequest(
                    packageName = "com.example.youtube",
                    budgetSeconds = 960,
                    usedSeconds = 960,
                    grantedSeconds = 900,
                ),
            )

        assertEquals(
            "The limit for today was 16 minutes, including 15 minutes a parent added, " +
                "and you have used 16 minutes.",
            bodyCopyFor(ui, ui.windowEndText(zone, locale)),
        )
    }

    // ---------------------------------------------------------------------- pause

    @Test
    fun `a pause says a parent paused this app, and when it ends`() {
        val ui =
            state(
                BlockRequest(
                    packageName = "com.example.youtube",
                    cause = BlockCause.PARENT_PAUSE,
                    windowEndMillis = pauseEndsAtMillis,
                ),
            )

        assertEquals("YouTube is paused for now", headlineFor(ui))
        assertEquals("3:15 PM", ui.windowEndText(zone, locale))
        assertEquals(
            "A parent has paused this app until 3:15 PM.",
            bodyCopyFor(ui, ui.windowEndText(zone, locale)),
        )
        assertEquals(
            "It comes back on its own when the pause ends. Emergency calls always work.",
            footerCopyFor(ui.cause),
        )
    }

    @Test
    fun `a pause with no deadline does not invent one`() {
        val ui = state(BlockRequest(packageName = "com.example.youtube", cause = BlockCause.PARENT_PAUSE))

        assertNull(ui.windowEndText(zone, locale))
        assertEquals("A parent has paused this app for now.", bodyCopyFor(ui, null))
    }

    // -------------------------------------------------------------------- bedtime

    @Test
    fun `bedtime is quiet hours, not a spent budget`() {
        val ui =
            state(
                BlockRequest(
                    packageName = "com.example.youtube",
                    cause = BlockCause.BEDTIME_DOWNTIME,
                    windowEndMillis = bedtimeEndsAtMillis,
                ),
            )

        assertEquals("YouTube is paused for bedtime", headlineFor(ui))
        assertEquals("7:00 AM", ui.windowEndText(zone, locale))
        assertEquals(
            "Quiet hours are active right now, so YouTube will open again at 7:00 AM.",
            bodyCopyFor(ui, ui.windowEndText(zone, locale)),
        )
        assertEquals(
            "A parent can adjust bedtime in the family portal. Emergency calls always work.",
            footerCopyFor(ui.cause),
        )
    }

    @Test
    fun `bedtime without a computed end says until morning rather than a false hour`() {
        val ui = state(BlockRequest(packageName = "com.example.youtube", cause = BlockCause.BEDTIME_DOWNTIME))

        assertNull(ui.windowEndText(zone, locale))
        assertEquals(
            "Quiet hours are active right now, so YouTube isn't available until morning.",
            bodyCopyFor(ui, null),
        )
    }

    // -------------------------------------------------------------- always blocked

    @Test
    fun `an always-blocked app never reads as a limit`() {
        val ui = state(BlockRequest(packageName = "com.example.youtube", cause = BlockCause.ALWAYS_BLOCKED))

        assertEquals("YouTube isn't available", headlineFor(ui))
        assertEquals(
            "This app is set to always blocked in your family plan, so it can't be opened on this phone.",
            bodyCopyFor(ui, null),
        )
        assertEquals(
            "A parent can change app rules in the family portal. Emergency calls always work.",
            footerCopyFor(ui.cause),
        )
        assertNull(ui.windowEndText(zone, locale))
    }

    // ------------------------------------------------------------------ can it ask

    @Test
    fun `daily limits and always-blocked apps, on a paired phone, offer the ask`() {
        assertTrue(state().canAsk)
        assertTrue(state(BlockRequest(packageName = "x", cause = BlockCause.ALWAYS_BLOCKED)).canAsk)
        assertFalse("an unpaired phone has no family to ask", state(enrolled = false).canAsk)
        assertFalse(
            "a blank package is not a block",
            state(BlockRequest(packageName = "", budgetSeconds = 60)).canAsk,
        )
        for (cause in listOf(BlockCause.BEDTIME_DOWNTIME, BlockCause.PARENT_PAUSE)) {
            assertFalse("$cause must not offer the ask", state(BlockRequest(packageName = "x", cause = cause)).canAsk)
        }
    }

    @Test
    fun `duration presets update the selected minutes and primary button label`() {
        val initial = state()
        assertEquals(15, initial.request.selectedMinutes)
        assertEquals("Ask for 15 more minutes", initial.request.primaryButtonLabel)

        val thirty = initial.withMinutes(30)
        assertEquals(30, thirty.request.selectedMinutes)
        assertEquals("Ask for 30 more minutes", thirty.request.primaryButtonLabel)

        val sixty = thirty.withMinutes(60)
        assertEquals(60, sixty.request.selectedMinutes)
        assertEquals("Ask for 60 more minutes", sixty.request.primaryButtonLabel)

        val invalid = sixty.withMinutes(999)
        assertEquals("unknown preset leaves selection unchanged", 60, invalid.request.selectedMinutes)
    }

    // --------------------------------------------------------------------- the bar

    @Test
    fun `the progress bar clamps and never divides by zero`() {
        assertEquals(1f, state().progressFraction, 0.0001f)
        assertEquals(
            0.5f,
            state(BlockRequest(packageName = "x", budgetSeconds = 3600, usedSeconds = 1800)).progressFraction,
            0.0001f,
        )
        assertEquals(
            "an over-limit day fills the bar rather than overflowing it",
            1f,
            state(BlockRequest(packageName = "x", budgetSeconds = 1800, usedSeconds = 2100)).progressFraction,
            0.0001f,
        )
        assertEquals(
            "a zero budget has no fraction to draw",
            1f,
            state(BlockRequest(packageName = "x", budgetSeconds = 0)).progressFraction,
            0.0001f,
        )
    }

    // ------------------------------------------------------------------- the reset

    @Test
    fun `selecting each reason preset updates BlockUiState and tapping it again clears it`() {
        val initial = state()

        for (reason in BlockRequestReasons.presets) {
            val selected = initial.withReason(reason)
            assertEquals(reason, selected.request.selectedReason)
            assertEquals(AskStatus.Idle, selected.request.status)
            assertNull(
                "tapping the selected reason clears it",
                selected.withReason(null).request.selectedReason,
            )
        }
    }

    @Test
    fun `a second block keeps nothing from the first`() {
        val used =
            state(
                reason = R.string.block_reason_homework,
                status = AskStatus.OfflineError("The limit still applies.", isOffline = false),
            ).withMinutes(60)
                .withCheckingApproval(true)
        val game =
            BlockRequest(
                packageName = "com.example.game",
                budgetSeconds = 960,
                usedSeconds = 2641,
                cause = BlockCause.PARENT_PAUSE,
                windowEndMillis = pauseEndsAtMillis,
            )

        val next = used.forBlock(game, appLabel = "Game", enrolled = true)

        assertEquals("com.example.game", next.packageName)
        assertEquals("Game", next.appLabel)
        assertEquals(BlockCause.PARENT_PAUSE, next.cause)
        assertEquals(960, next.budgetSeconds)
        assertEquals(2641, next.usedSeconds)
        assertEquals(pauseEndsAtMillis, next.windowEndMillis)
        assertNull("the first block's chip followed the child", next.request.selectedReason)
        assertEquals("the first block's duration followed the child", 15, next.request.selectedMinutes)
        assertFalse("the first block's checking state followed the child", next.request.isCheckingApproval)
        assertEquals(AskStatus.Idle, next.request.status)
        assertTrue(next.request.canSubmit)
    }

    @Test
    fun `repeating the same block intent produces the same fresh state`() {
        val request =
            BlockRequest(
                packageName = "com.example.game",
                budgetSeconds = 960,
                usedSeconds = 2641,
            )
        val stale =
            state(
                reason = R.string.block_reason_homework,
                status = AskStatus.OfflineError("old", false),
            )

        val first = stale.forBlock(request, appLabel = "Game", enrolled = true)
        val repeated = first.forBlock(request, appLabel = "Game", enrolled = true)

        assertEquals(first, repeated)
        assertNull(repeated.request.selectedReason)
        assertEquals(AskStatus.Idle, repeated.request.status)
    }

    @Test
    fun `an unpaired phone stays unpaired across a re-block`() {
        val next =
            BlockScreenState()
                .forBlock(BlockRequest(packageName = "x", budgetSeconds = 60), appLabel = "X", enrolled = false)

        assertFalse(next.canAsk)
    }

    // ---------------------------------------------------------------------- words

    @Test
    fun `one minute is singular and a partial minute is not zero`() {
        assertEquals("1 minute", minutesText(1))
        assertEquals("2 minutes", minutesText(2))
        assertEquals(0, wholeMinutes(0))
        assertEquals("thirty seconds used is a minute, not zero", 1, wholeMinutes(30))
        assertEquals(3, wholeMinutes(200))
    }

    @Test
    fun `every cause has a distinct headline`() {
        val headlines =
            BlockCause.entries.map { cause ->
                headlineFor(state(BlockRequest(packageName = "x", cause = cause)))
            }

        assertEquals("each cause must not reuse another's words", headlines.size, headlines.toSet().size)
    }
}
