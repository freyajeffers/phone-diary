package com.jeffers.phonediary.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.jeffers.phonediary.backup.RestoreGate
import com.jeffers.phonediary.ui.minimumTouchTarget

// The words a transfer screen says out loud, and the floor under every control that can
// move a diary between phones.
//
// Three things on these screens are invisible in a screenshot, and all three are things a
// person holding the phone is relying on:
//
// * **Silence while the phone works.** An export reads a whole diary, registers it with the
//   server and then erases this phone; an import reads a file, spends a one-time code and
//   writes it back. The screen drew a spinner and then a sentence that simply appeared, so
//   a person using TalkBack heard nothing between pressing the button and whatever came
//   next — no way to tell a slow export from one that never started. [BackupNoticeLine] is
//   a live region, so progress, the result and the refusal are all spoken.
// * **A refusal that arrives too quietly.** "Saving…" and "Backup written" can wait behind
//   whatever is being read; a failed import cannot, because by then the code is spent and
//   the next step is a parent. The tone decides the live-region mode, so a screen cannot
//   pick the wrong one by accident — and a consequence of the person's own choice, like
//   merging another phone's data into this one, interrupts too.
// * **A credential field with only a label.** The restore code is read aloud by a parent,
//   typed from a screen she is looking at, and spent on use; the field said none of that
//   under itself and carried no error description at all, so a code of the wrong length was
//   a silent dead end until a file had already been chosen. [RestoreCodeField] reads the
//   shape back as it is typed, in the one length the gate itself enforces, and puts the
//   sentence where TalkBack looks for it.
//
// Nothing here decides copy — the words stay with the screen that shows them — and nothing
// here names a colour literal: a notice is a Material role, so W02-19's OLED and
// high-contrast schemes arrive without touching these composables.

/**
 * One thing a transfer screen has to say, and whether it may interrupt.
 *
 * The type exists so the decision "does this interrupt?" travels with the message instead
 * of being made again at the call site: a screen builds a notice with the vocabulary that
 * matches what happened ([working], [calm], [warning], [failed]) and [BackupNoticeLine]
 * derives the live-region mode from it.
 */
data class BackupNotice(
    val sentence: String,
    val tone: Tone,
) {
    /** How a notice competes with what the person is already hearing. */
    enum class Tone {
        /** A job is running: a spinner beside a sentence that waits its turn. */
        Working,

        /** Something finished, or guidance that is not a consequence of a choice. */
        Calm,

        /** A consequence of what was just chosen, such as merging another phone's data. */
        Warning,

        /** A refusal, including a backup that would not open: this one interrupts. */
        Failed,
    }

    companion object {
        /** A job has started; the controls are busy and the sentence says what is running. */
        fun working(sentence: String): BackupNotice = BackupNotice(sentence, Tone.Working)

        /** A routine result or a standing note: it can wait its turn. */
        fun calm(sentence: String): BackupNotice = BackupNotice(sentence, Tone.Calm)

        /** What the person's own choice will cost: it is allowed to interrupt. */
        fun warning(sentence: String): BackupNotice = BackupNotice(sentence, Tone.Warning)

        /** A refusal. The person has to hear this one before doing anything else. */
        fun failed(sentence: String): BackupNotice = BackupNotice(sentence, Tone.Failed)
    }
}

/**
 * The live-region mode a tone maps to.
 *
 * Work and success wait; a warning and a refusal interrupt. Pure, so the mapping can be
 * tested without a renderer — this repository has no Compose test runtime — and
 * [BackupNoticeLine] is the only place that turns it into semantics.
 */
internal fun liveRegionFor(tone: BackupNotice.Tone): LiveRegionMode =
    when (tone) {
        BackupNotice.Tone.Working, BackupNotice.Tone.Calm -> LiveRegionMode.Polite
        BackupNotice.Tone.Warning, BackupNotice.Tone.Failed -> LiveRegionMode.Assertive
    }

/**
 * The line a transfer screen says out loud.
 *
 * A `Text` that merely appears is invisible to a screen reader: focus stays on the button
 * that was pressed and the sentence on the screen is never announced. As a live region the
 * node is spoken when its text changes, and [liveRegionFor] decides whether that waits
 * behind the current utterance or interrupts it.
 *
 * The spinner is sighted decoration beside a sentence that already says the same thing;
 * cleared from the semantics tree so it is not a second focus stop announcing "progress
 * bar" after the words.
 */
@Composable
fun BackupNoticeLine(
    notice: BackupNotice?,
    modifier: Modifier = Modifier,
) {
    if (notice == null) return
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .semantics(mergeDescendants = true) { liveRegion = liveRegionFor(notice.tone) },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (notice.tone == BackupNotice.Tone.Working) {
            CircularProgressIndicator(
                modifier = Modifier.size(16.dp).clearAndSetSemantics {},
                strokeWidth = 2.dp,
            )
        }
        Text(
            text = notice.sentence,
            style = MaterialTheme.typography.bodySmall,
            color =
                if (notice.tone == BackupNotice.Tone.Failed) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
        )
    }
}

/**
 * What the restore-code field says under itself.
 *
 * [isProblem] is what marks the field as wrong and attaches [sentence] to it as the error
 * description TalkBack reads on focus; the same sentence is the supporting text, so what is
 * seen and what is heard cannot drift.
 */
internal data class RestoreCodeHint(
    val sentence: String,
    val isProblem: Boolean = false,
)

/**
 * The shape of [raw] as the field reads it back.
 *
 * The length comes from [RestoreGate.RESTORE_CODE_LENGTH] — the same constant the gate
 * refuses on before it calls the server — so the hint and the refusal cannot disagree. Only
 * a code that is too long is an error: a shorter one is a code still being typed, and
 * saying so on every keystroke is nagging rather than help. Nothing here checks the
 * alphabet, because [RestoreGate] does not either: that knowledge lives on the server, and
 * a client-side opinion would be a second one to keep in step.
 */
internal fun restoreCodeHint(raw: String): RestoreCodeHint {
    val code = RestoreGate.normalize(raw)
    val length = RestoreGate.RESTORE_CODE_LENGTH
    return when {
        code.isEmpty() ->
            RestoreCodeHint("$length characters, read off the parent portal.")
        code.length > length ->
            RestoreCodeHint(
                "That is longer than a restore code, which is $length characters. Check it against the portal.",
                isProblem = true,
            )
        code.length < length ->
            RestoreCodeHint("${code.length} of $length characters.")
        else ->
            RestoreCodeHint("$length characters. The server checks the rest, and importing spends it.")
    }
}

/**
 * The one credential a transfer screen asks for, typed from a portal screen a parent is
 * reading aloud.
 *
 * Masked, on a keyboard that cannot silently rewrite it (password-type input turns off the
 * IME's suggestions and autocorrect, which would otherwise replace characters in a code
 * nobody can proof-read through the mask), and with its hint attached to the field instead
 * of floating below it: `supportingText` is where the shape is shown, `error()` is where
 * TalkBack looks for the reason a field is wrong, and `isError` is what draws it.
 *
 * The field also carries the gate's 48dp floor itself rather than inheriting Material's
 * default height: the floor is a promise this app makes about every control a finger presses,
 * and a promise that depends on a dependency's default is one that changes when the
 * dependency does.
 */
@Composable
fun RestoreCodeField(
    value: String,
    onValueChange: (String) -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val hint = restoreCodeHint(value)
    val state = rememberTextFieldState(initialText = value)
    LaunchedEffect(value) {
        if (state.text.toString() != value) {
            state.edit { replace(0, length, value) }
        }
    }
    LaunchedEffect(state) {
        snapshotFlow { state.text.toString() }.collect { typed ->
            if (typed != value) onValueChange(typed)
        }
    }
    OutlinedSecureTextField(
        state = state,
        modifier =
            modifier
                .fillMaxWidth()
                .minimumTouchTarget()
                .semantics { if (hint.isProblem) error(hint.sentence) },
        label = { Text(RESTORE_CODE_LABEL) },
        enabled = enabled,
        isError = hint.isProblem,
        supportingText = { Text(hint.sentence) },
        textObfuscationMode = TextObfuscationMode.Hidden,
        keyboardOptions =
            KeyboardOptions(
                keyboardType = KeyboardType.Password,
                capitalization = KeyboardCapitalization.Characters,
                autoCorrectEnabled = false,
                imeAction = ImeAction.Done,
            ),
    )
}

/**
 * A choice about what an import does to this phone, as one focus stop on the 48dp floor.
 *
 * The tick, its sentence and its state are one fact: drawn as a `Checkbox` beside a `Text`
 * they are two focus stops, and the second one — the sentence that says what the choice
 * means — is not even tappable. Toggling the row makes the words the target, and
 * `Role.Checkbox` keeps what TalkBack announces a checkbox rather than a button.
 */
@Composable
fun BackupChoiceRow(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .minimumTouchTarget()
                .toggleable(
                    value = checked,
                    enabled = enabled,
                    role = Role.Checkbox,
                    onValueChange = onCheckedChange,
                ).semantics(mergeDescendants = true) {
                    stateDescription =
                        if (checked) {
                            "On; existing data will be kept"
                        } else {
                            "Off; existing data will be replaced"
                        }
                },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

/** The field's label. The code's *meaning* is the screen's copy, not this file's. */
private const val RESTORE_CODE_LABEL = "Restore code from the parent portal"
