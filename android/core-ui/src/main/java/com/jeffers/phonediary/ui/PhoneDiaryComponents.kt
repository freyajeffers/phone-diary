package com.jeffers.phonediary.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp

// The v7 component kit: the shapes a phone screen is assembled from.
//
// Every screen in this app was drawing these seven things itself — a card, a tinted
// notice, a consent row, a button, a budget bar, a row of reason chips and the banner at
// the top of a status page — and each drawing was a little different: one card at a 12dp
// corner and another at 16, one button on the 48dp floor and another at Material's 40dp,
// one notice in the error colour because red is easy to reach for. The kit is one drawing
// of each, so a screen chooses *which* component it needs rather than re-deciding how it
// looks, and a later change to a card is a change in one file.
//
// Three rules hold for everything here:
//
// * **No colour literal.** Every fill, ink and boundary is a Material role or one of the
//   extended roles (`ok`, `okContainer`, `focus`), so a screen cannot go stale when a mode
//   is retuned. `PhoneDiaryComponentsTest` fails a hex value or a named colour in this
//   file, and so does the theme suite's own sweep of every screen.
// * **No raw measurement.** Sizes come from `PdComponentMetrics`, which carries the plan's
//   two numbers (a 56dp consent card, an 8dp bar) and scales the rest from the theme's 4dp
//   grid; a spacing comes from `PhoneDiarySpacing`, a corner from `PhoneDiaryRadii`.
// * **The floor belongs to the control.** Every component a finger presses applies
//   `minimumTouchTarget()`, so the 48dp floor is the kit's promise rather than a number a
//   screen is trusted to remember.
//
// Status vocabulary is shared with `PhoneDiaryBadges.kt`: a callout and a banner are built
// from the same five tones, the same silhouettes and the same glyphs as the badge, so
// "amber triangle" means the same thing at all three sizes and the 5 modes x 5 tones
// contrast measurement that guards the badge guards these too.

/**
 * A sheet of warm paper: one card, with an optional heading, lifted off the page.
 *
 * The fill is `surfaceBright`, the one container role that is *brighter than the surface it
 * sits on in both schemes* — near-white on warm paper, a lighter charcoal at night.
 * `surfaceContainerLowest` is the white card in light mode but the darkest step in dark
 * mode, so a card drawn on it would look pressed into the page at night; choosing a role by
 * its brightness rather than its name is what keeps one composable correct in both.
 *
 * The hairline border is decorative — it draws the edge, grouping is carried by the heading
 * and the inset — so nothing here depends on seeing a 1.5:1 line.
 *
 * [title] goes through [SectionHeading], which is the only place `heading()` is attached:
 * a card's title is a landmark TalkBack can jump between, not merely larger type.
 */
@Composable
fun PdCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(PhoneDiaryRadii.Xl),
        color = MaterialTheme.colorScheme.surfaceBright,
        border = BorderStroke(PhoneDiarySpacing.Hairline, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(PhoneDiarySpacing.Lg),
            verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm),
        ) {
            if (title != null) SectionHeading(text = title)
            content()
        }
    }
}

/**
 * A tinted block for one thing the screen has to say, in the tone that matches what it is.
 *
 * The tone owns the container, the boundary and the ink (through [pdBadgeColors]), so the
 * block is legible in every mode without the caller naming a colour — and the same measured
 * pair that guards a badge guards this. There is no title: a notice that needs two lines of
 * heading is a card ([PdCard]), and one that needs a heading *and* a tone is a banner
 * ([PdStatusBanner]).
 *
 * [announce] is for the message that appears in answer to an action, where the person's
 * focus is still on the button they pressed and a sentence that merely appears is never
 * heard. Standing guidance — the explanation of what push wake-ups do — leaves it false,
 * because a live region that fires on first composition announces a page, not an answer.
 * The politeness itself comes from [pdLiveRegion], so the tone cannot be drawn as a quiet
 * note and announced as an interruption.
 */
@Composable
fun PdCalloutBox(
    sentence: String,
    modifier: Modifier = Modifier,
    tone: PdBadgeTone = PdBadgeTone.Neutral,
    announce: Boolean = false,
) {
    val colors = pdBadgeColors(tone)
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(PhoneDiaryRadii.Md),
        color = colors.container,
        border = BorderStroke(PhoneDiarySpacing.Hairline, colors.border),
    ) {
        Text(
            text = sentence,
            modifier =
                Modifier
                    .padding(PhoneDiarySpacing.Lg)
                    .semantics { if (announce) liveRegion = pdLiveRegion(tone) },
            style = MaterialTheme.typography.bodySmall,
            color = colors.content,
        )
    }
}

/**
 * A single-stop spoken summary container whose children are cleared from the semantics tree.
 *
 * Unlike `semantics(mergeDescendants = true) { contentDescription = speech }` — which leaves
 * child `Text` nodes in the merged announcement and causes TalkBack to speak the same words
 * twice — `clearAndSetSemantics` replaces descendant text with [speech], built by
 * [summarySpeech] from the same strings the block draws.
 *
 * [announce] defaults off so standing copy stays quiet on first composition; callers opt in
 * when a state resolves while focus is elsewhere, announcing politely.
 */
@Composable
fun PdSummaryCard(
    speech: String,
    modifier: Modifier = Modifier,
    announce: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier =
            modifier.clearAndSetSemantics {
                contentDescription = speech
                if (announce) liveRegion = LiveRegionMode.Polite
            },
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs),
        content = content,
    )
}

/**
 * One consent category: what it records, where it stands, and the one forward action.
 *
 * Consent is the surface where a screen is most tempted to improvise, and where improvisation
 * costs the most: the app may only ever add a grant, never take one back, so the control is
 * a verb the person presses rather than a switch that can be flipped. This card shows the
 * three facts as one spoken sentence on a 56dp card — one step above a control's floor,
 * because this is a decision rather than a tap — and draws a check when the category is
 * enabled.
 *
 * The check is a `Canvas`, not an image, so it is crisp at any density and takes the
 * action's own colour (a graphical object against the card, measured with the palette's
 * `primary`-on-`surfaceBright` pair). It is drawn rather than switched on, and how long
 * that takes is the platform's business: [pdMotionDuration] multiplies the token's 120ms by
 * the system's animator duration scale, so a person who set animations to *off* gets the
 * tick immediately instead of a control that moves anyway. The check is decorative to the
 * tree — the sentence already says "Enabled on this phone and recorded by the server" — so
 * it is cleared from the semantics and the card stays one focus stop.
 *
 * [actionLabel] may be null: a category with nothing left to grant shows the state and no
 * button, which is the forward-only rule expressed as layout rather than as copy. [busy]
 * spins the button that is working; [enabled] is the section's own "one grant at a time",
 * so a row that is merely waiting is disabled without claiming to be the one running.
 */
@Composable
fun PdConsentCard(
    title: String,
    body: String,
    status: String,
    modifier: Modifier = Modifier,
    checked: Boolean = false,
    actionLabel: String? = null,
    busy: Boolean = false,
    enabled: Boolean = true,
    onAction: () -> Unit = {},
) {
    // Read once per window by PdMotionProvider, not per frame here. Android's animator
    // duration scale is a developer setting the person chose deliberately; a scale of zero
    // means "do not animate", which is why the duration collapses to zero rather than the
    // animation being skipped by eye.
    val durationScale = LocalMotionScale.current
    val checkProgress by
        animateFloatAsState(
            targetValue = if (checked) 1f else 0f,
            animationSpec =
                tween(
                    durationMillis = pdMotionDuration(MotionTokens.FAST, durationScale),
                ),
            label = "pd-consent-check",
        )
    val checkColor = MaterialTheme.colorScheme.primary

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(PhoneDiaryRadii.Xl),
        color = MaterialTheme.colorScheme.surfaceBright,
        border = BorderStroke(PhoneDiarySpacing.Hairline, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier =
                Modifier
                    .padding(PhoneDiarySpacing.Lg)
                    .heightIn(min = PdComponentMetrics.ConsentCardHeight),
            verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Md),
        ) {
            // One swipe per category rather than four. The sentence is built by
            // `summarySpeech` from the same strings the card draws, so what is heard and
            // what is seen cannot drift apart. This is the one card whose sentence can
            // change while the reader is elsewhere — the status arrives from the server — so
            // it asks to be told, politely, when it does. Everything else on this screen
            // stays quiet until something draws its attention.
            PdSummaryCard(
                speech = summarySpeech(title, body, status),
                announce = true,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Md),
                ) {
                    Canvas(
                        modifier =
                            Modifier
                                .size(PdComponentMetrics.CheckSize)
                                .clearAndSetSemantics {},
                    ) {
                        drawPdCheckmark(checkProgress, checkColor)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs)) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = body,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = status,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (actionLabel != null) {
                PdPrimaryButton(
                    label = actionLabel,
                    enabled = enabled && !busy,
                    loading = busy,
                    onClick = onAction,
                )
            }
        }
    }
}

/**
 * The screen's main verb: filled, on the floor, and able to say it is working.
 *
 * [loading] is the inline spinner rather than a second sentence in a brighter colour: the
 * label is the caller's ("Checking in…"), the spinner is the channel that survives a glance,
 * and `enabled = enabled && !loading` is what stops a second press while the first is in
 * flight. The spinner is cleared from the semantics tree, because the sentence beside it
 * already says what is happening and a second focus stop announcing "progress bar" is noise.
 *
 * Its colour is [LocalContentColor], not `primary`: a filled button inverts its content, and
 * a spinner drawn in the container's colour on the container would be invisible.
 */
@Composable
fun PdPrimaryButton(
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    loading: Boolean = false,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        modifier = modifier.minimumTouchTarget(),
        enabled = enabled && !loading,
        colors =
            ButtonDefaults.buttonColors(
                // Material's alpha-composited disabled colours are below 3:1 in the dark
                // schemes. Keep the disabled state visually distinct while leaving the
                // control disabled to accessibility services.
                disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
    ) {
        if (loading) {
            CircularProgressIndicator(
                modifier =
                    Modifier
                        .size(PdComponentMetrics.SpinnerSize)
                        .clearAndSetSemantics {},
                color = LocalContentColor.current,
                strokeWidth = PdComponentMetrics.SpinnerStroke,
            )
            Spacer(Modifier.width(PhoneDiarySpacing.Sm))
        }
        Text(label)
    }
}

/**
 * The second action: a real button, drawn in outline rather than filled.
 *
 * It exists so a screen with two verbs can say which one is the point without demoting the
 * other to a text link — *Check in now* is filled, *Enable push wake-ups* is outlined, and a
 * parent can tell which one the app wants them to press. The boundary is the theme's
 * `outline`, which clears 3:1 against the page in every mode, so the button is still a
 * control for someone who cannot see its fill.
 */
@Composable
fun PdSecondaryButton(
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.minimumTouchTarget(),
        enabled = enabled,
        colors =
            ButtonDefaults.outlinedButtonColors(
                disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
        border = ButtonDefaults.outlinedButtonBorder(enabled = enabled),
    ) {
        Text(label)
    }
}

/**
 * The action that destroys something: filled in the failure container, never in the accent.
 *
 * A destructive confirm is the one button that must not look like the happy path. It takes
 * the error container and its own ink — a measured pair in all five modes — rather than a
 * saturated red the palette does not own, so *Export and clear* is recognisably a
 * consequence and recognisably this product.
 */
@Composable
fun PdDangerButton(
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        modifier = modifier.minimumTouchTarget(),
        enabled = enabled,
        colors =
            ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
    ) {
        Text(label)
    }
}

/**
 * One budget: the sentence, the badge that names its state, the bar, and — when time was
 * granted today — where it came from.
 *
 * The whole row is a single accessibility node. `mergeDescendants` turns the sentence, the
 * badge and the bar into one swipe, and the range is attached to that node, so a screen
 * reader hears the number the bar draws instead of a second opinion from an unlabelled
 * progress widget. [announced] is null for an app that is no longer installed: its rule
 * survives, but there is no remaining time to draw and a full bar under "This limit no
 * longer applies" would be a claim the sentence denies.
 *
 * [urgency] is the third channel over the same fact — a word and a silhouette for the reader
 * who cannot compare a bar's length or a tint's hue — and it is drawn *inside* the merged
 * row on purpose: a badge beside the merged node would be a second swipe that says the same
 * thing as the first. It is the caller's decision and the enum's vocabulary, so the badge
 * cannot name one state while the bar draws another.
 *
 * The sentence reports what is *left*, while the bar shows the consumed fraction from empty
 * to full. The numbers are set in tabular figures so a countdown that ticks from 10 to 9
 * minutes does not shift the sentence under the child's eyes. The merged node also carries
 * the concrete used/limit content description when the caller supplies it.
 *
 * The range is passed in rather than computed here: `LimitsSummary.progress` is the one
 * place that decides what a spent budget announces, and a component that recomputed it
 * would be a second opinion about the same fact.
 */
@Composable
fun PdLimitProgressRow(
    sentence: String,
    fraction: Float,
    modifier: Modifier = Modifier,
    announced: ProgressBarRangeInfo? = null,
    contentDescription: String? = null,
    note: String? = null,
    urgency: LimitUrgency? = null,
) {
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .semantics(mergeDescendants = true) {
                    announced?.let { range ->
                        progressBarRangeInfo = range
                        contentDescription?.let { description -> this.contentDescription = description }
                    }
                },
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs),
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            // The badge is a word and the sentence is a count, and at 200% type on a narrow
            // phone the badge alone is wider than the line the sentence needs: sharing the
            // row left the sentence four characters wide, so "Browser" broke across two
            // lines. The two stack instead of sharing when the row is narrower than thirteen
            // of the reader's own type sizes — 208dp at 100% (narrower than any phone this
            // app draws on, so nothing changes) and 416dp at 200% (wider than all of them,
            // which is exactly when sharing stops working). The badge is drawn inside the
            // same merged node either way, so the row is still one TalkBack stop.
            val stacked = maxWidth < PD_LIMIT_ROW_INLINE_WIDTH * LocalDensity.current.fontScale
            val badge: @Composable () -> Unit = {
                if (urgency != null) {
                    PdStatusBadge(
                        label = stringResource(urgency.labelRes),
                        tone = urgency.tone,
                    )
                }
            }
            val sentenceText: @Composable (Modifier) -> Unit = { rowModifier ->
                Text(
                    text = sentence,
                    modifier = rowModifier,
                    style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            if (stacked) {
                Column(verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs)) {
                    sentenceText(Modifier)
                    badge()
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm),
                ) {
                    // The sentence takes whatever the badge does not need, so the two share a
                    // line on a normal phone and a longer sentence wraps inside its share.
                    sentenceText(Modifier.weight(1f))
                    badge()
                }
            }
        }
        if (announced != null) {
            LinearProgressIndicator(
                progress = { fraction },
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(PdComponentMetrics.BarHeight)
                        .clearAndSetSemantics {},
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
                strokeCap = StrokeCap.Round,
                // The bar is a budget, not a media player: no gap between the fill and the
                // track, and no stop dot at the end for a child to read as a bug.
                gapSize = 0.dp,
                drawStopIndicator = {},
            )
            if (note != null) {
                Text(
                    text = note,
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * The reasons a child can give, as chips that wrap and still clear the floor.
 *
 * A `Row` would clip the fifth chip at 200% font scale on a narrow phone, and a clipped chip
 * is a reason the child cannot give; [FlowRow] wraps instead. A Material chip is 32dp tall,
 * so each one is lifted to the 48dp floor with [minimumTouchTarget] — the chip stays a chip
 * to the eye and becomes a target to the thumb.
 *
 * Tapping the selected chip again clears it, which is why the callback takes a nullable id:
 * a child who picked "Homework" by mistake must be able to say nothing rather than being
 * stuck with the first answer they touched. [reasons] are string resources, so the words
 * live in `strings.xml` and this file never spells a reason.
 *
 * Selection is said twice, because a fill alone is not a state a colour-blind reader can
 * see: the chosen chip grows a check mark, and every chip carries a `stateDescription` so
 * TalkBack says "Selected" or "Not selected" rather than leaving the reader to guess from
 * the tint.
 */
@Composable
fun PdReasonChipGroup(
    reasons: List<Int>,
    selected: Int?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onSelect: (Int?) -> Unit,
) {
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm),
    ) {
        reasons.forEach { reason ->
            val isSelected = selected == reason
            FilterChip(
                selected = isSelected,
                onClick = { onSelect(if (isSelected) null else reason) },
                label = { Text(stringResource(reason)) },
                leadingIcon =
                    if (isSelected) {
                        {
                            Icon(
                                painter = painterResource(R.drawable.ic_pd_check),
                                contentDescription = null,
                                modifier = Modifier.size(PdComponentMetrics.GlyphSize),
                            )
                        }
                    } else {
                        null
                    },
                enabled = enabled,
                modifier =
                    Modifier
                        .minimumTouchTarget()
                        .semantics {
                            stateDescription = if (isSelected) "Selected" else "Not selected"
                        },
            )
        }
    }
}

/**
 * A semantic-safe banner container with unmerged slots for an optional [SectionHeading]
 * title, cleared decorative leading visuals, an optional live-region body, and an optional
 * action.
 *
 * Keeping the heading and body in separate unmerged nodes ensures TalkBack exposes only
 * [title] as a heading landmark (WCAG 2.2 SC 1.3.1) and reads [body] once without container
 * `contentDescription` duplication (WCAG 2.2 SC 4.1.2). Decorative leading visuals (mark,
 * icon, or spinner) are always cleared from semantics inside the leading slot.
 */
@Composable
fun PdBanner(
    tone: PdBadgeTone,
    modifier: Modifier = Modifier,
    title: String? = null,
    titleStyle: TextStyle = MaterialTheme.typography.titleLarge,
    body: String? = null,
    bodyStyle: TextStyle = MaterialTheme.typography.bodyMedium,
    announce: Boolean = false,
    shape: Shape = RoundedCornerShape(PhoneDiaryRadii.Md),
    leading: (@Composable (PdBadgeColors) -> Unit)? = null,
    action: (@Composable () -> Unit)? = null,
) {
    val colors = pdBadgeColors(tone)
    val verticalPadding = if (title != null) PhoneDiarySpacing.Lg else PhoneDiarySpacing.Md
    val rowSpacing = if (title != null) PhoneDiarySpacing.Md else PhoneDiarySpacing.Sm
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        color = colors.container,
        contentColor = colors.content,
        border = BorderStroke(PhoneDiarySpacing.Hairline, colors.border),
    ) {
        Column(
            modifier =
                Modifier.padding(
                    horizontal = PhoneDiarySpacing.Lg,
                    vertical = verticalPadding,
                ),
            verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Md),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(rowSpacing),
            ) {
                if (leading != null) {
                    Row(
                        modifier = Modifier.clearAndSetSemantics {},
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(rowSpacing),
                    ) {
                        leading(colors)
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs)) {
                    if (title != null) {
                        SectionHeading(
                            text = title,
                            modifier =
                                Modifier.semantics {
                                    if (announce && body == null) liveRegion = pdLiveRegion(tone)
                                },
                            style = titleStyle,
                            color = colors.content,
                        )
                    }
                    if (body != null) {
                        Text(
                            text = body,
                            modifier =
                                Modifier.semantics {
                                    if (announce) liveRegion = pdLiveRegion(tone)
                                },
                            style = bodyStyle,
                            color = colors.content,
                        )
                    }
                }
            }
            if (action != null) {
                action()
            }
        }
    }
}

/**
 * The strip at the top of a status page: what state this phone is in, in one tone.
 *
 * Thin wrapper over [PdBanner] carrying the shared badge silhouette and glyph alongside a
 * standalone [SectionHeading] title, an optional body sentence with tone-matched live-region
 * politeness, and an optional action control.
 */
@Composable
fun PdStatusBanner(
    tone: PdBadgeTone,
    title: String,
    modifier: Modifier = Modifier,
    sentence: String? = null,
    titleStyle: TextStyle = MaterialTheme.typography.titleLarge,
    announce: Boolean = false,
    action: (@Composable () -> Unit)? = null,
) {
    PdBanner(
        tone = tone,
        modifier = modifier,
        title = title,
        titleStyle = titleStyle,
        body = sentence,
        announce = announce,
        leading = { colors ->
            Canvas(Modifier.size(PdComponentMetrics.MarkSize)) {
                drawPdBadgeMark(tone.shape, colors.content)
            }
            Icon(
                painter = painterResource(tone.icon),
                contentDescription = null,
                tint = colors.icon,
                modifier = Modifier.size(PdComponentMetrics.GlyphSize),
            )
        },
        action = action,
    )
}
