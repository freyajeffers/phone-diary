package com.jeffers.phonediary.guard

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The block screen's structure, read from the composables' own bodies.
 *
 * This repository has no Compose test runtime, so the things a device test cannot check
 * cheaply — the four-parameter ceiling, that the cause badge never relies on colour, that
 * the status band speaks the politeness its tone implies, that a second block is one
 * assignment — are read where they are written, the same idiom `WindowThemeTest` uses for
 * the launch window.
 */
class BlockScreenContractTest {
    private val screenCode = codeOnly(mainSource("java/com/jeffers/phonediary/guard/BlockScreen.kt"))
    private val activityCode = codeOnly(mainSource("java/com/jeffers/phonediary/guard/BlockActivity.kt"))
    private val screen = functionBody(screenCode, "fun BlockScreen(")

    /** The component kit, where the chips, the bar and the buttons are drawn. */
    private fun kit(): String = codeOnly(mainSource("java/com/jeffers/phonediary/ui/PhoneDiaryComponents.kt"))

    @Test
    fun `BlockScreen takes four parameters, the plan's ceiling`() {
        assertEquals(4, parameterCount())
        assertTrue(
            "the guard's facts and the ask's progress travel as named bundles",
            screenCode.contains("state: BlockScreenState"),
        )
        assertTrue(
            "the reason bundle is part of the screen state, not a sixth argument",
            screen.contains("state.request."),
        )
    }

    @Test
    fun `a block cause is drawn with a glyph and a word, not a colour`() {
        val badge = functionBody(screenCode, "private fun CauseBadge(")

        assertTrue("the badge names the cause", badge.contains("cause.badgeLabel"))
        assertTrue("the badge draws a glyph", badge.contains("causeIcon(cause)"))
        assertEquals(
            "every cause has its own icon",
            BlockCause.entries.size,
            Regex("""BlockCause\.\w+ -> R\.drawable\.\w+""").findAll(functionBody(screenCode, "private fun causeIcon(")).count(),
        )
    }

    @Test
    fun `the headline is a heading through the one owner, and the causes differ`() {
        val summary = functionBody(screenCode, "private fun BlockSummaryCard(")
        assertTrue(summary.contains("SectionHeading("))
        assertFalse(
            "heading() belongs to SectionHeading, never to this screen",
            summary.contains("heading()"),
        )
        val stateSource = codeOnly(mainSource("java/com/jeffers/phonediary/guard/BlockScreenState.kt"))
        val headlines = functionBody(stateSource, "fun headlineFor(")
        for (cause in BlockCause.entries) {
            assertTrue("no headline for $cause", headlines.contains("BlockCause.${cause.name} ->"))
        }
    }

    @Test
    fun `the bar is drawn only for a daily limit`() {
        val summary = functionBody(screenCode, "private fun BlockSummaryCard(")
        assertTrue(summary.contains("state.cause == BlockCause.DAILY_LIMIT && state.budgetSeconds > 0"))
        assertTrue(summary.contains("PdLimitProgressRow("))
        assertTrue(
            "the bar announces the numbers it draws",
            summary.contains("announced ="),
        )
    }

    @Test
    fun `the reasons are the kit's chips, and only while they can still matter`() {
        assertTrue(screen.contains("PdReasonChipGroup("))
        assertTrue(
            "a chip that cannot change the ask is hidden, not merely locked",
            screen.contains("if (state.request.showsReasonSelector)"),
        )
        val chips = functionBody(kit(), "fun PdReasonChipGroup(")
        assertTrue("the chips must wrap", chips.contains("FlowRow("))
        assertTrue("the reasons must be chips", chips.contains("FilterChip("))
        assertTrue("every chip carries the 48dp floor", chips.contains(".minimumTouchTarget()"))
        assertTrue(
            "the screen passes every reason preset to the chip group",
            screen.contains("reasons = BlockRequestReasons.presets"),
        )
        assertTrue(
            "the screen derives selection from BlockUiState",
            screen.contains("selected = state.request.selectedReason"),
        )
        assertTrue(
            "the screen sends chip taps back through its state callback",
            screen.contains("onSelect = onSelectReason"),
        )
        assertTrue(
            "a selected chip says so without relying on the fill",
            chips.contains("stateDescription = if (isSelected) \"Selected\" else \"Not selected\""),
        )
        assertTrue("a selected chip grows a check mark", chips.contains("leadingIcon"))
    }

    @Test
    fun `a reason chip tap updates the BlockUiState selection`() {
        assertTrue(
            "BlockActivity owns the chip callback",
            activityCode.contains("onSelectReason = { reason ->"),
        )
        assertTrue(
            "a chip tap writes the selected reason into BlockUiState",
            activityCode.contains("state = state.withReason(reason)"),
        )
    }

    @Test
    fun `a chip's words come from strings xml, not from the composable`() {
        assertTrue(functionBody(kit(), "fun PdReasonChipGroup(").contains("Text(stringResource(reason))"))
        assertFalse("a chip label is spelled inline", screen.contains("\"Homework\""))
    }

    @Test
    fun `the ask button and the chips answer to the status, not to the tap`() {
        assertEquals(
            "the button and the chips both lock once a request is on its way",
            2,
            Regex("""enabled = state\.request\.canSubmit""").findAll(screen).count(),
        )
        assertTrue(screen.contains("PdPrimaryButton("))
        assertTrue(screen.contains("PdSecondaryButton("))
        assertTrue(
            "the send spinner rides the button",
            screen.contains("loading = state.request.status is AskStatus.Sending"),
        )
    }

    @Test
    fun `every status state has a tone and a message the band can speak`() {
        val band = functionBody(screenCode, "private fun AskStatusBanner(")
        val tone = functionBody(screenCode, "private fun toneFor(")

        assertTrue("AskStatusBanner delegates to PdBanner", band.contains("PdBanner("))
        assertTrue("the band announces updates as a live region", band.contains("announce = true"))
        assertTrue("the band body carries the formatted status announcement", band.contains("body = announcement"))
        assertFalse("the band must not duplicate child Text in contentDescription", band.contains("contentDescription = announcement"))
        assertTrue(
            "a failure is announced assertively",
            tone.contains("is AskStatus.OfflineError -> PdBadgeTone.Bad"),
        )
        for (status in listOf("is AskStatus.Sent", "is AskStatus.Approved", "is AskStatus.Sending", "is AskStatus.Denied")) {
            assertTrue("$status has no tone", tone.contains(status))
        }
    }

    @Test
    fun `the band is hidden while nothing has been asked`() {
        assertTrue(screen.contains("if (state.request.status !is AskStatus.Idle)"))
    }

    @Test
    fun `the screen scrolls so Close cannot be pushed off the bottom`() {
        assertTrue(screen.contains("verticalScroll(rememberScrollState())"))
    }

    @Test
    fun `a second block replaces the whole screen in one assignment`() {
        val newIntent = functionBody(activityCode, "override fun onNewIntent(intent: Intent)")

        assertTrue(newIntent, newIntent.contains("showBlock(readBlock(intent))"))
        assertFalse(
            "a field-by-field reset is the bug this card fixes: one field is always forgotten",
            newIntent.contains("selectedReason ="),
        )
        assertTrue(
            "the in-flight ask is cancelled with the block it belonged to",
            newIntent.contains("askJob?.cancel()"),
        )
        assertTrue(
            "the recheck timer belongs to the old block and is cleared",
            newIntent.contains("lastCheckAt = 0L"),
        )
        assertTrue(newIntent.contains("setIntent(intent)"))
        assertTrue(newIntent.contains("requestGeneration++"))
    }

    @Test
    fun `the counters come from the new intent alone`() {
        val readBlock =
            activityCode
                .substringAfter("private fun readBlock(intent: Intent): BlockRequest")
                .substringBefore("private fun showBlock(")

        assertFalse(
            "an extra the intent does not carry must not inherit the previous block's number",
            readBlock.contains("state."),
        )
        assertTrue(readBlock, readBlock.contains("getIntExtra(EXTRA_BUDGET_SECONDS, 0)"))
        assertTrue(readBlock, readBlock.contains("getIntExtra(EXTRA_USED_SECONDS, 0)"))
        assertTrue(readBlock, readBlock.contains("getStringExtra(EXTRA_PACKAGE).orEmpty()"))
        assertTrue("the cause travels with the block", readBlock.contains("getStringExtra(EXTRA_BLOCK_CAUSE)"))
    }

    @Test
    fun `a result that arrives after the child moved on is dropped`() {
        assertTrue("the staleness rule is one function the Activity calls", activityCode.contains("private fun applyAskResult("))
        assertTrue(activityCode.contains("generation != currentGeneration"))
        assertTrue(activityCode.contains("state.packageName != askedFor"))
        assertTrue("a stale answer leaves the screen unchanged", activityCode.contains("return state"))
        assertTrue("a failed ask reaches the child as a sentence", activityCode.contains("AskStatus.fromResult(result)"))
        assertFalse("the raw error message must not be interpolated", activityCode.contains("Could not ask:"))
        assertFalse("no server code belongs on this screen", activityCode.contains("CONFLICT_STATE"))
    }

    @Test
    fun `a parent's answer is read, and a denial has somewhere to land`() {
        assertTrue(activityCode.contains("latestTimeRequestState(pkg)"))
        assertTrue(activityCode.contains("verdict == \"denied\""))
        assertTrue(activityCode.contains("AskStatus.Denied()"))
        assertTrue(
            "a yes is shown for one beat so the child sees why the screen closed",
            activityCode.contains("AskStatus.Approved("),
        )
        assertTrue(activityCode.contains("delay(APPROVED_DISMISS_DELAY_MS)"))
    }

    @Test
    fun `the guard classifies every block it launches`() {
        val service = codeOnly(mainSource("java/com/jeffers/phonediary/guard/AppGuardService.kt"))

        assertTrue(service.contains("cause = BlockCause.PARENT_PAUSE"))
        assertTrue(service.contains("cause = BlockCause.BEDTIME_DOWNTIME"))
        assertTrue(service.contains("BlockCause.ALWAYS_BLOCKED else BlockCause.DAILY_LIMIT"))
        assertTrue(
            "the screen is told which cause it is showing",
            service.contains("putExtra(BlockActivity.EXTRA_BLOCK_CAUSE, cause.wireValue)"),
        )
        assertTrue(service.contains("putExtra(BlockActivity.EXTRA_WINDOW_END_MILLIS, windowEndMillis)"))
    }

    /** How many parameters `BlockScreen` declares, counting only top-level commas. */
    private fun parameterCount(): Int {
        val signature = screenCode.indexOf("fun BlockScreen(")
        require(signature >= 0) { "BlockScreen is gone" }
        val open = screenCode.indexOf('(', signature)
        var depth = 0
        var close = -1
        for (index in open until screenCode.length) {
            when (screenCode[index]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) {
                        close = index
                        break
                    }
                }
            }
        }
        require(close > open) { "BlockScreen's parameter list is unbalanced" }
        // The declaration ends with a trailing comma (ktlint's rule), which is not a
        // parameter and must not be counted as one.
        val parameters = screenCode.substring(open + 1, close).trimEnd().removeSuffix(",")
        if (parameters.isBlank()) return 0
        var nested = 0
        var commas = 0
        for (character in parameters) {
            when (character) {
                '(' -> nested++
                ')' -> nested--
                ',' -> if (nested == 0) commas++
            }
        }
        return commas + 1
    }
}
