package com.jeffers.phonediary.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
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
//
// Nothing here decides copy — the words stay with the screen that shows them — and nothing
// here names a colour literal: a card is a Material role, so W02-19's OLED and
// high-contrast modes arrive without touching these composables.

/** The smallest a control may be: 48dp, the floor for a finger and for WCAG 2.2 target size. */
val MinimumTouchTarget: Dp = 48.dp

/** Applies [MinimumTouchTarget] to a control, keeping a taller one as tall as it is. */
fun Modifier.minimumTouchTarget(): Modifier = heightIn(min = MinimumTouchTarget)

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
 * A warm-paper card: one sheet lifted off the page, with a heading that is a heading.
 *
 * The fill is `surfaceBright`, which is the one container role that is *brighter than the
 * surface it sits on in both schemes* — near-white on warm paper, a lighter charcoal at
 * night. `surfaceContainerLowest` is the white card in light mode but the darkest step in
 * dark mode, so a card drawn on it would look pressed into the page at night; picking a
 * role by its brightness instead of its name is what keeps one composable correct in both.
 * The hairline border is decorative: it draws the edge (1.5:1, the same rule the portal's
 * `--line` follows) while grouping is carried by the heading and the inset, so nothing
 * depends on seeing a 1.5:1 line.
 *
 * [title] may be null for a card whose first line is already a merged summary — the
 * collection rows do that, and a heading repeating their label would be read twice.
 */
@Composable
fun WarmPaperCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceBright,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (title != null) SectionHeading(text = title)
            content()
        }
    }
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
 */
@Composable
fun SummaryBlock(
    speech: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier =
            modifier.semantics(mergeDescendants = true) {
                contentDescription = speech
            },
        verticalArrangement = Arrangement.spacedBy(4.dp),
        content = content,
    )
}

/**
 * The sentence a [SummaryBlock] speaks, from the fragments it draws.
 *
 * Each part becomes its own sentence — a label ("App usage") gains the full stop it does
 * not have on screen, and a part that already ends a sentence keeps its own mark — because
 * joined with spaces the way Compose merges descendants, three sentences arrive as one run
 * of words with the boundaries lost. Blank parts are dropped rather than spoken as pauses.
 */
internal fun summarySpeech(vararg parts: String): String =
    parts
        .map(String::trim)
        .filter(String::isNotEmpty)
        .joinToString(" ") { part -> if (part.last() in SENTENCE_ENDS) part else "$part." }

/** The one line a primary action needs: its label, its floor, and whether it can be pressed. */
@Composable
fun PrimaryAction(
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        modifier = modifier.minimumTouchTarget(),
        enabled = enabled,
    ) { Text(label) }
}

/** A quiet action — a link out of the screen rather than its main verb — with the same floor. */
@Composable
fun TextAction(
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    TextButton(
        onClick = onClick,
        modifier = modifier.minimumTouchTarget(),
    ) { Text(label) }
}

/** The marks that already end a sentence, including the ellipsis a keyboard can type. */
private val SENTENCE_ENDS = charArrayOf('.', '!', '?', '…')
