package com.jeffers.phonediary.ui

import androidx.compose.ui.semantics.LiveRegionMode
import com.jeffers.phonediary.backup.RestoreGate
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.pairedHomeSource
import com.jeffers.phonediary.screens.BackupNotice
import com.jeffers.phonediary.screens.liveRegionFor
import com.jeffers.phonediary.screens.restoreCodeHint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The transfer screens' accessibility contract, in the two parts a JVM test can hold:
 *
 * 1. the tone-to-live-region mapping and the restore-code hint, which are arithmetic on
 *    strings and enums and can be tested exactly;
 * 2. where the semantics and the 48dp floor are attached, which is structure and is
 *    therefore read out of the composables' own bodies — the same way
 *    `OnboardingAccessibilityTest` reads the setup screen and `WindowThemeTest` reads the
 *    launch window out of the resources.
 *
 * What this cannot prove is how TalkBack sounds on a handset: this repository has no Compose
 * test runtime, and the child's phone holds a release-signed build. It proves that a silent
 * status line, an assertive "Saving…", a credential field without an error description or a
 * recovery control under 48dp cannot come back without a failing test.
 */
class BackupAccessibilityTest {
    private fun mainActivity(): String = mainSource("java/com/jeffers/phonediary/MainActivity.kt")

    private fun pairedScreen(): String = pairedHomeSource()

    private fun transferFlow(): String = mainSource("java/com/jeffers/phonediary/screens/TransferBackupFlow.kt")

    private fun components(): String = mainSource("java/com/jeffers/phonediary/screens/BackupAccessibility.kt")

    @Test
    fun `work and success wait their turn while a warning and a refusal interrupt`() {
        assertEquals(LiveRegionMode.Polite, liveRegionFor(BackupNotice.Tone.Working))
        assertEquals(LiveRegionMode.Polite, liveRegionFor(BackupNotice.Tone.Calm))
        assertEquals(LiveRegionMode.Assertive, liveRegionFor(BackupNotice.Tone.Warning))
        assertEquals(LiveRegionMode.Assertive, liveRegionFor(BackupNotice.Tone.Failed))
    }

    @Test
    fun `each kind of notice keeps its sentence and gets its own tone`() {
        assertEquals("Writing the backup…", BackupNotice.working("Writing the backup…").sentence)
        assertEquals(BackupNotice.Tone.Working, BackupNotice.working("x").tone)
        assertEquals(BackupNotice.Tone.Calm, BackupNotice.calm("x").tone)
        assertEquals(BackupNotice.Tone.Warning, BackupNotice.warning("x").tone)
        assertEquals(BackupNotice.Tone.Failed, BackupNotice.failed("x").tone)
    }

    @Test
    fun `an empty field asks for the code rather than reporting a fault`() {
        val hint = restoreCodeHint("")
        assertFalse("nothing typed is not an error", hint.isProblem)
        assertTrue(hint.sentence, hint.sentence.startsWith("10 characters"))
    }

    @Test
    fun `a code still being typed says how much is there and nothing else`() {
        val hint = restoreCodeHint("ABCDE")
        assertFalse("a short code is a code in progress, not a mistake", hint.isProblem)
        assertEquals("5 of 10 characters.", hint.sentence)
    }

    @Test
    fun `a code longer than a restore code is a problem with an action in it`() {
        val hint = restoreCodeHint("ABCDEFGHIJK")
        assertTrue(hint.isProblem)
        assertTrue(hint.sentence, hint.sentence.contains("longer than a restore code"))
        assertTrue(hint.sentence, hint.sentence.contains("Check it against the portal"))
    }

    @Test
    fun `a full-length code is accepted as a shape and says it is spent on use`() {
        val hint = restoreCodeHint("ABCDEFGHIJ")
        assertFalse(hint.isProblem)
        assertTrue(hint.sentence, hint.sentence.contains("importing spends it"))
    }

    @Test
    fun `the hint reads a code the way the gate does`() {
        // Dashes, spaces and lowercase are what a phone keyboard adds to a code read off a
        // screen; the gate normalises them away, so the hint has to count the same way.
        assertEquals(10, RestoreGate.normalize("abcd-efgh-ij").length)
        assertFalse(restoreCodeHint("abcd-efgh-ij").isProblem)
        assertTrue(restoreCodeHint("abcd-efgh-ij").sentence.startsWith("10 characters"))
        assertEquals(
            "${RestoreGate.normalize("abcd efgh i").length} of 10 characters.",
            restoreCodeHint("abcd efgh i").sentence,
        )
    }

    @Test
    fun `the length comes from the gate rather than a second copy of it`() {
        val hint = functionBody(components(), "fun restoreCodeHint(")
        assertTrue(
            "a code length typed here would drift from the one the gate refuses on",
            hint.contains("RestoreGate.RESTORE_CODE_LENGTH"),
        )
        assertFalse("the field may not spell the length itself", hint.contains("10 characters"))
    }

    @Test
    fun `the transfer screen speaks its progress, its result and its refusals`() {
        val screen = functionBody(transferFlow(), "fun BackupSection(")

        assertTrue("the status line has to be a live region", screen.contains("BackupNoticeLine(notice = notice)"))
        assertTrue("progress is said, not just spun", screen.contains("BackupNotice.working("))
        assertTrue(screen.contains("BackupNotice.calm("))
        assertTrue(screen.contains("BackupNotice.failed("))
        // W02-26 moved the credential and the merge choice into the restore gate, which the
        // section draws by its own composable; the assertions below read that body.
        assertTrue("the restore gate is the section's credential step", screen.contains("RestoreGateSection("))
        assertTrue(screen.contains("PrimaryAction("))
        assertTrue(screen.contains("TextAction("))
        assertFalse("a message plus a busy flag can disagree about what is running", screen.contains("busy = true"))
        assertFalse("a plain status string is never announced", screen.contains("status ="))

        val gate = functionBody(transferFlow(), "fun RestoreGateSection(")
        assertTrue("a restore code is a field with a hint", gate.contains("RestoreCodeField("))
        assertTrue("the merge choice is one focus stop on the floor", gate.contains("BackupChoiceRow("))
        assertTrue(
            "the merge warning is a consequence of a choice",
            functionBody(transferFlow(), "fun importNotice(").contains("BackupNotice.warning("),
        )
    }

    @Test
    fun `no control on the transfer screen skips the floor or the live region`() {
        val screen = functionBody(transferFlow(), "fun BackupSection(")
        listOf("Button(", "TextButton(", "Checkbox(", "OutlinedTextField(", "CircularProgressIndicator(").forEach { bare ->
            assertFalse(
                "a bare $bare on this screen skips the 48dp floor or the announcement that replaces it",
                Regex("(?<![A-Za-z])${Regex.escape(bare)}").containsMatchIn(screen),
            )
        }
        val transfer = functionBody(transferFlow(), "fun TransferScreen(")
        assertTrue("the way back is a control too", transfer.contains("TextAction("))
        assertFalse(
            "a bare TextButton skips the floor",
            Regex("(?<![A-Za-z])TextButton\\(").containsMatchIn(transfer),
        )
    }

    @Test
    fun `the child's copy is a live region on the same floor`() {
        // The export is the sixth card of the child home — "Your copy of this diary" — and the
        // recovery controls belong to the screen that draws all six.
        val copy = functionBody(pairedScreen(), "fun DiaryCopyCard(")

        assertTrue(copy.contains("BackupNoticeLine(notice = exportNotice)"))
        assertTrue("reading a whole diary takes long enough to say so", copy.contains("BackupNotice.working("))
        assertTrue(copy.contains("BackupNotice.calm("))
        assertTrue(copy.contains("BackupNotice.failed("))
        assertFalse("a plain string status is silent to a screen reader", copy.contains("exportState"))
        assertTrue("the child's export is the one action that writes a file", copy.contains("PrimaryAction("))

        // The two recovery controls on the screen: pairing again, which is the way out of a
        // phone whose setup lapsed, as a primary action and behind its own confirmation. Both
        // are drawn only when the caller offered a callback, because a managed phone may not
        // re-pair itself (R9-AN-01). They live on the Settings page now, so the whole home is
        // read rather than the file the single screen used to be.
        val screen = pairedScreen()
        assertTrue(
            "the primary re-pair button must open the confirmation, never re-pair directly",
            screen.contains("PrimaryAction(label = \"Pair this phone again\", onClick = { confirmingState.show() })"),
        )
        assertFalse("no control may re-pair without the confirmation", Regex("onClick\\s*=\\s*rePair\\b").containsMatchIn(screen))
        assertTrue("a managed phone is told why, rather than shown a dead control", screen.contains("MANAGED_SENTENCE"))
    }

    @Test
    fun `the shared components carry the semantics they promise`() {
        val source = components()

        val line = functionBody(source, "fun BackupNoticeLine(")
        assertTrue(
            "a notice that is not a live region is a sentence nobody hears",
            line.contains("liveRegion = liveRegionFor(notice.tone)"),
        )
        assertTrue("the sentence and its spinner are one announcement", line.contains("mergeDescendants = true"))
        assertTrue(
            "the spinner is decoration beside the words, not a second focus stop",
            line.contains("clearAndSetSemantics"),
        )

        val field = functionBody(source, "fun RestoreCodeField(")
        assertTrue(
            "the reason a code is wrong has to be reachable from the field",
            field.contains("error(hint.sentence)"),
        )
        assertTrue(field.contains("supportingText = { Text(hint.sentence) }"))
        assertTrue("a restore code is a credential read aloud", field.contains("OutlinedSecureTextField("))
        assertTrue("the keyboard may not rewrite a code nobody can proof-read", field.contains("autoCorrectEnabled = false"))
        assertTrue("the gate's field states the 48dp floor itself", field.contains("minimumTouchTarget()"))
        assertTrue(field.contains("isError = hint.isProblem"))

        val choice = functionBody(source, "fun BackupChoiceRow(")
        assertTrue("the row, not the tick, is the control", choice.contains("toggleable("))
        assertTrue(choice.contains("role = Role.Checkbox"))
        assertTrue("the tick is decoration once the row is toggled", choice.contains("onCheckedChange = null"))
        assertTrue("the row carries the 48dp floor", choice.contains("minimumTouchTarget()"))
        assertTrue("the merged row exposes its checked state to TalkBack", choice.contains("stateDescription"))

        val gate = functionBody(transferFlow(), "fun RestoreGateSection(")
        assertTrue(
            "the safe choice is clearly labeled for sighted and screen-reader users",
            gate.contains("Keep existing data on this phone (recommended)"),
        )
        assertTrue("the row remains one merged accessibility target", choice.contains("mergeDescendants = true"))
        assertFalse(
            "a second floor declaration would be a second number to keep in step",
            source.contains("val MinimumTouchTarget"),
        )
    }

    @Test
    fun `the app still declares its functions under the detekt cap`() {
        // W02-08's hard invariant, counted the way detekt counts it: one budget for the file's
        // own declarations and a separate, larger one for the activity's members. The regex is
        // anchored for that reason — an indented `fun` is a class member, and counting those
        // against the file's eleven made a screen look over budget while detekt reported zero.
        val source = codeOnly(mainActivity())
        val fileFunctions =
            Regex("(?m)^(private\\s+|internal\\s+|public\\s+)?fun\\s+")
                .findAll(source)
                .count()
        assertTrue("MainActivity declares $fileFunctions functions; detekt's file cap is 11", fileFunctions <= 11)
        val members =
            Regex("(?m)^\\s+(override\\s+)?(private\\s+|internal\\s+|public\\s+)?fun\\s+")
                .findAll(source)
                .count()
        assertTrue("the activity declares $members members; detekt's class cap is 25", members <= 25)
        // W02-26 moved the transfer flow into `screens/TransferBackupFlow.kt`; the activity's budget
        // is only real if the flow stays out of it, so this asserts the move rather than a
        // comment about it.
        assertFalse("the transfer flow is not the activity's business any more", source.contains("fun BackupSection("))
        assertFalse(source.contains("fun TransferScreen("))
        assertTrue(
            "the transfer flow lives in its own file",
            codeOnly(transferFlow()).contains("fun BackupSection("),
        )
    }
}
