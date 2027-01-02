package com.jeffers.phonediary.ui

import androidx.compose.ui.semantics.LiveRegionMode
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.pairedHomeSource
import com.jeffers.phonediary.screens.BackupNotice
import com.jeffers.phonediary.screens.DEFAULT_KEEP_EXISTING
import com.jeffers.phonediary.screens.ExportClearGate
import com.jeffers.phonediary.screens.importEnabled
import com.jeffers.phonediary.screens.importNotice
import com.jeffers.phonediary.screens.liveRegionFor
import com.jeffers.phonediary.stringResources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The transfer flow's contract, in the two halves a JVM test can hold.
 *
 * The first half is arithmetic: whether the import action is available, and what the merge
 * choice does to the tone of the sentence beside it. The second half is structure — the
 * restore gate's controls on the 48dp floor, the destructive export behind its own question,
 * and the flow living in its own file rather than in `MainActivity`'s function budget — read
 * out of the composables' own bodies, the same way `BackupAccessibilityTest` reads the pieces
 * it shares.
 *
 * What this cannot prove is how the screen lays out on a handset at 200% font scale, or how
 * TalkBack reads the confirmation; this repository has no Compose test runtime. It proves the
 * gate cannot lose its floor, the destructive control cannot stop being the danger button,
 * and the flow cannot quietly move back into the activity.
 */
class TransferBackupFlowTest {
    private fun flow(): String = mainSource("java/com/jeffers/phonediary/screens/TransferBackupFlow.kt")

    private fun mainActivity(): String = mainSource("java/com/jeffers/phonediary/MainActivity.kt")

    @Test
    fun `importing needs a code and a screen that is not already moving a diary`() {
        assertFalse(importEnabled(paired = false, code = "", busy = false))
        assertFalse("whitespace is not a code", importEnabled(paired = false, code = "   ", busy = false))
        assertTrue(importEnabled(paired = false, code = "ABCDEFGHJK", busy = false))
        assertFalse(
            "a running transfer is not a second one",
            importEnabled(paired = false, code = "ABCDEFGHJK", busy = true),
        )
        assertFalse(
            "a paired phone has live state to protect",
            importEnabled(paired = true, code = "ABCDEFGHJK", busy = false),
        )
    }

    @Test
    fun `merging is a consequence the phone announces and replacing is the calm default`() {
        val merge = importNotice(keepExisting = true)
        assertEquals(BackupNotice.Tone.Warning, merge.tone)
        assertTrue(merge.sentence, merge.sentence.contains("merge"))
        assertTrue(merge.sentence, merge.sentence.contains("neither"))
        assertEquals(LiveRegionMode.Assertive, liveRegionFor(merge.tone))

        val replace = importNotice(keepExisting = false)
        assertEquals(BackupNotice.Tone.Calm, replace.tone)
        assertTrue(replace.sentence, replace.sentence.contains("clears this phone first"))
        assertEquals(LiveRegionMode.Polite, liveRegionFor(replace.tone))
    }

    @Test
    fun `keep existing is the safe default and reaches the restore apply path`() {
        assertTrue("the restore UI must default to preserving local data", DEFAULT_KEEP_EXISTING)
        val section = functionBody(flow(), "fun BackupSection(")
        assertTrue(section.contains("mutableStateOf(DEFAULT_KEEP_EXISTING)"))
        assertTrue(section.contains("clearExisting = !keepExisting"))
    }

    @Test
    fun `the restore gate is the code and the merge choice on the floor`() {
        val gate = functionBody(flow(), "fun RestoreGateSection(")

        assertTrue("the gate asks for the code with the field that carries its hint", gate.contains("RestoreCodeField("))
        assertTrue("the merge choice is one focus stop on the floor", gate.contains("BackupChoiceRow("))
        assertTrue(gate.contains("importNotice("))
        assertFalse("a bare text field would skip the floor", Regex("(?<![A-Za-z])OutlinedTextField\\(").containsMatchIn(gate))
        assertFalse("a bare tick beside the sentence would be a second focus stop", Regex("(?<![A-Za-z])Checkbox\\(").containsMatchIn(gate))
    }

    @Test
    fun `the destructive export asks first and draws the danger control`() {
        val section = functionBody(flow(), "fun BackupSection(")

        assertTrue("exporting erases the diary, so it asks first", section.contains("ExportClearDialog("))
        assertTrue("the export/import pair wraps rather than clips", section.contains("PdActionFlow {"))
        assertTrue(section.contains("Export backup"))
        assertTrue("a completed export cannot be started again", section.contains("!exportGate.isStarted"))
        assertTrue("the import action's enablement is one decision", section.contains("importEnabled("))

        val dialog = functionBody(flow(), "private fun ExportClearDialog(")
        assertTrue("the destructive confirm is the kit's danger button", dialog.contains("PdDangerButton("))
        assertTrue(dialog.contains("PdDangerButton(label = \"Export and clear\")"))
        assertTrue("the way out is a control with the same floor", dialog.contains("TextAction(label = \"Cancel\""))
        assertFalse("a bare TextButton skips the floor", Regex("(?<![A-Za-z])TextButton\\(").containsMatchIn(dialog))
    }

    @Test
    fun `the restore copy says settings rather than a diary restore`() {
        val flow = flow()
        val onboarding = mainSource("java/com/jeffers/phonediary/screens/OnboardingScreen.kt")
        val strings = stringResources()

        assertFalse("restore must not promise the diary history", flow.contains("Restore a diary"))
        assertFalse("the onboarding entry must not promise a diary restore", onboarding.contains("Restore or export a diary"))
        assertTrue(
            "the transfer screen names what comes back",
            flow.contains("R.string.transfer_intro") && strings.contains("Restore this phone\\'s settings"),
        )
        assertTrue(
            "the paired-phone note says what is moved",
            flow.contains("R.string.transfer_already_paired_note") &&
                strings.contains("To move settings") &&
                strings.contains("onto this phone"),
        )
        assertTrue("the onboarding entry says what comes back", onboarding.contains("Restore or export settings"))
    }

    @Test
    fun `the child export asks for an explicit window and labels the file with the returned one`() {
        val paired = pairedHomeSource()

        assertTrue("the export passes an explicit start", paired.contains("from = DiaryExport.ALL_DIARY_START"))
        assertTrue("the export passes the explicit ceiling", paired.contains("limit = DiaryExport.MAX_LIMIT"))
        assertTrue("the manifest uses the server's echoed start", paired.contains("exported.from.toString()"))
        assertTrue("the manifest uses the server's echoed end", paired.contains("exported.to.toString()"))
        assertFalse("no caller may fall back to the literal 'all' window", paired.contains("\"all\""))
    }

    @Test
    fun `the transfer flow left the activity and stays inside its own budget`() {
        val main = codeOnly(mainActivity())
        assertFalse("the flow is not the activity's business any more", main.contains("fun BackupSection("))
        assertFalse(main.contains("fun TransferScreen("))

        val flowFunctions =
            Regex("(?m)^(private\\s+|internal\\s+|public\\s+)?fun\\s+")
                .findAll(codeOnly(flow()))
                .count()
        assertTrue("the transfer flow declares $flowFunctions functions; detekt's file cap is 11", flowFunctions <= 11)
        assertTrue("the transfer flow is the file the activity calls", codeOnly(flow()).contains("fun BackupSection("))
    }

    @Test
    fun `cancel leaves the phone untouched and confirmation can start only one clear`() {
        val gate = ExportClearGate()

        assertTrue("the export action opens a confirmation question", gate.open())
        assertTrue(gate.isDialogOpen)
        assertTrue("cancel closes only the question", gate.cancel())
        assertFalse(gate.isDialogOpen)
        assertFalse("cancel never starts a destructive operation", gate.isStarted)
        assertFalse("there is no confirmation after cancel", gate.confirm())

        assertTrue(gate.open())
        assertTrue("the first explicit confirmation starts the clear", gate.confirm())
        assertFalse(gate.isDialogOpen)
        assertTrue(gate.isStarted)
        assertFalse("a second confirmation cannot start a second clear", gate.confirm())
        assertFalse("an in-flight clear cannot open another confirmation", gate.open())
    }

    @Test
    fun `the confirmation names the deletion and keeps cancel first and focused`() {
        val source = flow()
        val dialog = functionBody(source, "private fun ExportClearDialog(")
        val cancel = dialog.indexOf("TextAction(label = \"Cancel\"")
        val danger = dialog.indexOf("PdDangerButton(label = \"Export and clear\"")
        val strings = stringResources()

        assertTrue(
            "the dialog names each local data class it deletes",
            dialog.contains("R.string.transfer_export_dialog_body") && strings.contains("diary database"),
        )
        assertTrue(strings.contains("settings and preferences"))
        assertTrue(strings.contains("pairing"))
        assertTrue(strings.contains("wrapping key"))
        assertTrue("cancel is rendered before the destructive action", cancel >= 0 && cancel < danger)
        assertTrue("cancel receives the initial focus", dialog.contains("cancelFocusRequester.requestFocus()"))
        assertTrue(dialog.contains("focusRequester(cancelFocusRequester)"))
        assertTrue(
            "the clear button is guarded against repeat taps",
            functionBody(source, "fun BackupSection(").contains("exportGate.confirm()"),
        )
    }
}
