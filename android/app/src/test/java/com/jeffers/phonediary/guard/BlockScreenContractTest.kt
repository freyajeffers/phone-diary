package com.jeffers.phonediary.guard

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The block screen's structure, read from the composable's own body.
 *
 * This repository has no Compose test runtime, so the things a device test cannot check
 * cheaply — that the chips wrap, that they are chips and not buttons, that each is a 48dp
 * target, that the ask button answers to the state — are read where they are written, the
 * same idiom `WindowThemeTest` uses for the launch window.
 */
class BlockScreenContractTest {
    private val code = codeOnly(mainSource("java/com/jeffers/phonediary/guard/BlockActivity.kt"))
    private val screen = functionBody(code, "private fun BlockScreen(")

    /** The component kit, where the chips and the floor are drawn now. */
    private fun kit(): String = codeOnly(mainSource("java/com/jeffers/phonediary/ui/PhoneDiaryComponents.kt"))

    @Test
    fun `BlockScreen stays under the four-parameter ceiling`() {
        val count = parameterCount()

        assertTrue("BlockScreen takes $count parameters; the plan's ceiling is four", count <= 4)
        assertTrue("the screen must be driven by the one state value", code.contains("state: BlockUiState"))
    }

    @Test
    fun `the reasons are the kit's chips in a wrapping row`() {
        assertTrue("the screen draws its reasons through the kit", screen.contains("PdReasonChipGroup("))
        // A Row would clip the fifth chip at 200% font scale on a narrow phone, and a
        // clipped chip is a reason the child cannot give; a Material chip is 32dp tall, and
        // the plan asks for a 48dp target. Both live in the component now.
        val chips = functionBody(kit(), "fun PdReasonChipGroup(")
        assertTrue("the chips must wrap", chips.contains("FlowRow("))
        assertTrue("the reasons must be chips", chips.contains("FilterChip("))
    }

    @Test
    fun `every chip carries its selected state and a 48dp target`() {
        val chips = functionBody(kit(), "fun PdReasonChipGroup(")
        assertTrue(chips, chips.contains("selected = isSelected"))
        assertTrue(
            "a Material chip is 32dp tall; the plan asks for a 48dp target",
            chips.contains("modifier = Modifier.minimumTouchTarget()"),
        )
        assertTrue("the screen hands the group the child's choice", screen.contains("selected = state.selectedReason"))
    }

    @Test
    fun `tapping the chosen chip again clears it`() {
        val chips = functionBody(kit(), "fun PdReasonChipGroup(")
        assertTrue(
            "the group owns the toggle: a second tap on the chosen chip means no reason",
            chips.contains("onSelect(if (isSelected) null else reason)"),
        )
        assertTrue(
            "and the screen turns that nullable answer into the event",
            screen.contains("BlockUiEvent.ChooseReason(reason)"),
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
            Regex("enabled = state\\.askEnabled").findAll(screen).count(),
        )
        assertTrue(screen, screen.contains("BlockUiEvent.Ask"))
    }

    @Test
    fun `the sentence under the button is the state's own, and it is announced`() {
        assertTrue(screen, screen.contains("state.askSentence?.let"))
        assertTrue(
            "a sentence that appears silently is not an answer the child hears",
            screen.contains("liveRegion = LiveRegionMode.Polite"),
        )
    }

    @Test
    fun `the screen scrolls so Close cannot be pushed off the bottom`() {
        assertTrue(screen, screen.contains("verticalScroll(rememberScrollState())"))
    }

    @Test
    fun `a second block replaces the whole session in one assignment`() {
        val newIntent = functionBody(code, "override fun onNewIntent(intent: Intent)")

        assertTrue(
            newIntent,
            newIntent.contains("session = session.nextBlock(readBlock(intent))"),
        )
        assertFalse(
            "a field-by-field reset is the bug this card fixes: one field is always forgotten",
            newIntent.contains("askState"),
        )
    }

    @Test
    fun `the counters come from the new intent alone`() {
        val readBlock =
            code
                .substringAfter("private fun readBlock(intent: Intent): BlockRequest")
                .substringBefore("override fun onCreate")

        assertFalse(
            "an extra the intent does not carry must not inherit the previous block's number",
            readBlock.contains("session"),
        )
        assertTrue(readBlock, readBlock.contains("getIntExtra(EXTRA_BUDGET_SECONDS, 0)"))
        assertTrue(readBlock, readBlock.contains("getIntExtra(EXTRA_USED_SECONDS, 0)"))
        assertTrue(readBlock, readBlock.contains("getStringExtra(EXTRA_PACKAGE).orEmpty()"))
    }

    @Test
    fun `a failed ask reaches the child as a sentence, not as a server message`() {
        assertTrue(code, code.contains("session.failed(error)"))
        assertFalse("the raw error message must not be interpolated", code.contains("Could not ask:"))
        assertFalse("no server code belongs on this screen", code.contains("CONFLICT_STATE"))
    }

    /** How many parameters `BlockScreen` declares, counting only top-level commas. */
    private fun parameterCount(): Int {
        val signature = code.indexOf("private fun BlockScreen(")
        require(signature >= 0) { "BlockScreen is gone" }
        val open = code.indexOf('(', signature)
        var depth = 0
        var close = -1
        for (index in open until code.length) {
            when (code[index]) {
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
        val parameters = code.substring(open + 1, close).trimEnd().removeSuffix(",")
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

    @Test
    fun `the parameter counter counts a union-typed parameter as one`() {
        // The counter is what enforces the ceiling, so it is worth knowing it is right:
        // `onEvent: (BlockUiEvent) -> Unit` contains parentheses and must still count once.
        assertEquals(2, parameterCount())
    }
}
