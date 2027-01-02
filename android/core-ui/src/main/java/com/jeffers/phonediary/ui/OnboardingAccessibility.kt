package com.jeffers.phonediary.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// The pieces the setup and collection screens share to be readable by eye and by TalkBack.
// Three things are easy to get wrong on a screen made of paragraphs, and all three are
// invisible in a screenshot:
//
// * **A title that is only bold.** TalkBack cannot navigate by headings if the headings
//   are just `Text` in a larger size, so a parent listening to the setup screen hears one
//   undifferentiated run of sentences and cannot jump to "What is kept".
// * **A fact split into three focus stops.** A category's name, what it records and where
//   it stands are one thing; read as three separate swipes they are three unrelated
//   fragments, and the last one arrives after the listener has moved on.
// * **A control smaller than a finger.** 48dp is the floor both Android's guidance and
//   WCAG 2.2's target size settle on. Material reserves it for its own components while
//   the theme's minimum-interactive size is in play; asserting it on the control means the
//   floor belongs to this screen rather than to whichever Material version resolves.
// * **A focus order that is not the drawing order.** Every card here is a Column, so
//   Compose walks it top to bottom — title, body, action — which is the order a listener
//   should hear. An explicit traversalIndex would let someone reorder the reader away from
//   what is on screen, and none of these cards is laid out out of reading order, so none
//   carries one.
//
// Previews for the primitives live in a separate file, so this one stays at its API
// surface; one in-place preview of the summary block sits here, because it is the block
// a card draws and the default it demonstrates. The matrix — every primitive in light,
// dark and at 200% type — is where the three failures above become visible.
//
// Nothing here decides copy — the words stay with the screen that shows them — and nothing
// here names a colour literal: a card is a Material role, so W02-19's OLED and
// high-contrast modes arrive without touching these composables.

/** The smallest a control may be: 48dp, the floor for a finger and for WCAG 2.2 target size. */
val MinimumTouchTarget: Dp = 48.dp

/** Applies [MinimumTouchTarget] to a control in both dimensions, keeping a taller or wider one as it is. */
fun Modifier.minimumTouchTarget(): Modifier = sizeIn(minWidth = MinimumTouchTarget, minHeight = MinimumTouchTarget)

/**
 * A section title TalkBack announces as a heading.
 *
 * `heading()` is what puts the screen on a screen reader's heading list; without it the
 * size of the type is the only thing that says "this starts a section", and a listener
 * has no way to move between sections at all. The size is a parameter because a screen
 * title and a card title are the same landmark at two scales.
 */
@Composable
fun SectionHeading(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.titleMedium,
    color: Color = MaterialTheme.colorScheme.onSurface,
) {
    Text(
        text = text,
        modifier = modifier.semantics { heading() },
        style = style,
        color = color,
    )
}

/**
 * One line of a list, where the bullet is decoration rather than information.
 *
 * A `Text("•")` beside the sentence is a second focus stop that says "bullet" — five of
 * them in a row before the sentence anyone wanted to hear. Cleared from the semantics tree
 * so the line is announced once, as the sentence.
 */
@Composable
fun BulletLine(
    text: String,
    modifier: Modifier = Modifier,
) {
    Row(modifier = modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Text(
            text = "•",
            modifier =
                Modifier
                    .padding(end = 8.dp)
                    .clearAndSetSemantics {},
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/**
 * A small block of text that only makes sense heard as one thing.
 *
 * The children are merged into a single focus stop and the node's description is [speech],
 * so one swipe moves past the whole fact. The sentence is built by [summarySpeech] from
 * the same strings the block draws, which is the only way the spoken sentence and the
 * visible one cannot drift apart: there is one set of words, laid out once.
 *
 * [announce] is for the case where the sentence itself changes while the reader is
 * elsewhere — a permission that flips, a state that resolves from "checking" to a value.
 * A live region says it once, politely, and only because the caller asked: a card that is
 * merely standing still must not be read aloud again when it is composed. Assertive is
 * deliberately not offered here, because a state change is context and an interruption is
 * for a failure that needs the reader's attention now, which [PdCalloutBox] and
 * [PdStatusBanner] already announce by tone.
 */
@Composable
fun SummaryBlock(
    speech: String,
    modifier: Modifier = Modifier,
    announce: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier =
            modifier.semantics(mergeDescendants = true) {
                contentDescription = speech
                // Only the caller asks to be told when the words change. A live region that
                // fires on first composition reads the page aloud, which is why the default
                // is false and why a standing card is not announced.
                if (announce) liveRegion = LiveRegionMode.Polite
            },
        verticalArrangement = Arrangement.spacedBy(4.dp),
        content = content,
    )
}

/**
 * The summary block as a card draws it, with the default semantics.
 *
 * Standing copy must not announce itself: a live region that fires on first composition
 * reads the page aloud, and this is the block a card shows while nothing has changed. The
 * matrix for every primitive — light, dark and at 200% type — is in the previews file
 * beside this one.
 */
@Preview(name = "Summary block in place, light", showBackground = true)
@Composable
private fun SummaryBlockInPlacePreview() {
    PhoneDiaryTheme(PhoneDiaryThemeMode.Light) {
        SummaryBlock(
            speech = summarySpeech("App usage", "Which apps are in the foreground and for how long.", "Not enabled."),
        ) {
            Text("App usage", style = MaterialTheme.typography.bodyLarge)
            Text(
                "Which apps are in the foreground and for how long.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Not enabled.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * The sentence a [SummaryBlock] speaks, from the fragments it draws.
 *
 * Each part becomes its own sentence — a label ("App usage") gains the full stop it does
 * not have on screen, and a part that already ends a sentence keeps its own mark — because
 * joined with spaces the way Compose merges descendants, three sentences arrive as one run
 * of words with the boundaries lost. Blank parts are dropped rather than spoken as pauses.
 */
fun summarySpeech(vararg parts: String): String =
    parts
        .map(String::trim)
        .filter(String::isNotEmpty)
        .joinToString(" ") { part -> if (part.last() in SENTENCE_ENDS) part else "$part." }

/**
 * The v0.5 name for [PdPrimaryButton], kept for the screens that were written before the kit.
 *
 * The button — its floor, its inline spinner and its content colour — is drawn in the kit
 * now, so a screen that says `PrimaryAction` and one that says `PdPrimaryButton` press the
 * same control. [PdPrimaryButton] additionally takes `loading`, which the transfer screen's
 * busy states were spelling out as a sentence.
 */
@Composable
fun PrimaryAction(
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    PdPrimaryButton(label = label, modifier = modifier, enabled = enabled, onClick = onClick)
}

/** A quiet action — a link out of the screen rather than its main verb — with the same floor. */
@Composable
fun TextAction(
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    TextButton(
        onClick = onClick,
        modifier = modifier.minimumTouchTarget(),
        enabled = enabled,
        colors =
            ButtonDefaults.textButtonColors(
                disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
    ) { Text(label) }
}

/** The marks that already end a sentence, including the ellipsis a keyboard can type. */
private val SENTENCE_ENDS = charArrayOf('.', '!', '?', '…')
