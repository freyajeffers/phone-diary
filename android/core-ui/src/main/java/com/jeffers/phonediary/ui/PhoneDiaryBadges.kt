package com.jeffers.phonediary.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The five shapes a badge's leading mark can take.
 *
 * Geometry, not hue, is the channel a colour-blind reader still has: a circle, a
 * triangle, a square, a diamond and a bar are five different silhouettes at seven
 * dp. The order matters only in that [Bad] is a square rather than an octagon — an
 * octagon at badge size rounds off into a circle, which was the one outcome this
 * channel exists to prevent.
 */
enum class PdBadgeShape {
    Circle,
    Triangle,
    Square,
    Diamond,
    Bar,
}

/**
 * The five tones a badge can carry, and the shape each one owns.
 *
 * One shape per tone and one tone per shape: the portal's `BADGE_TONES` table says
 * the same thing, and `PhoneDiaryBadgesTest` asserts that no two tones here claim the
 * same silhouette. The drawable is the semantic glyph — a tick, a warning triangle, a
 * cross, a shield, a clock — not a coloured dot, because the glyph is the channel that
 * survives a greyscale screenshot.
 */
enum class PdBadgeTone(
    val shape: PdBadgeShape,
    val icon: Int,
) {
    Ok(PdBadgeShape.Circle, R.drawable.ic_pd_check),
    Warn(PdBadgeShape.Triangle, R.drawable.ic_pd_alert),
    Bad(PdBadgeShape.Square, R.drawable.ic_pd_cross),
    Active(PdBadgeShape.Diamond, R.drawable.ic_pd_shield),
    Neutral(PdBadgeShape.Bar, R.drawable.ic_pd_hourglass),
}

/**
 * The four colours a badge is drawn from, resolved once per tone and mode.
 *
 * [content] is the label's ink and is deliberately the mode's reading ink
 * (`onSurface`) rather than the tone's own on-container colour. On the portal the
 * soft containers are pale enough to carry their ink at 9.45:1, so there the label is
 * tone-coloured; Android's dark containers are deeper — the amber one measured 7.49:1
 * against its own cream and the sage one 7.05:1 — and a badge that missed the AAA
 * floor on one surface would make the claim false on both. The tone still reaches the
 * reader three ways: the container, the [icon] and the [border].
 */
@androidx.compose.runtime.Immutable
data class PdBadgeColors(
    val container: Color,
    val content: Color,
    val icon: Color,
    val border: Color,
)

/**
 * The four colours for [tone], given the mode's scheme and extended roles.
 *
 * Pure rather than composable so the contrast test can call it for all five modes
 * without a composition — the repo has no Compose test runtime, and a measurement that
 * cannot run is a measurement nobody makes. `PhoneDiaryBadgesTest` walks 5 modes x 5
 * tones through this function and fails a pair under its WCAG floor.
 *
 * Every value is a Material role or an extended role; nothing here spells a hex, so a
 * retuned palette is one file.
 */
fun pdBadgeColors(
    tone: PdBadgeTone,
    scheme: androidx.compose.material3.ColorScheme,
    extended: PhoneDiaryExtendedColors,
): PdBadgeColors {
    val border = scheme.outline
    return when (tone) {
        PdBadgeTone.Ok -> PdBadgeColors(extended.okContainer, scheme.onSurface, extended.ok, border)
        PdBadgeTone.Warn -> PdBadgeColors(scheme.tertiaryContainer, scheme.onSurface, scheme.tertiary, border)
        PdBadgeTone.Bad -> PdBadgeColors(scheme.errorContainer, scheme.onSurface, scheme.error, border)
        PdBadgeTone.Active -> PdBadgeColors(scheme.primaryContainer, scheme.onSurface, scheme.primary, border)
        PdBadgeTone.Neutral ->
            PdBadgeColors(scheme.surfaceVariant, scheme.onSurface, scheme.onSurfaceVariant, border)
    }
}

/** The same mapping, in the mode the theme is drawing. */
@Composable
fun pdBadgeColors(tone: PdBadgeTone): PdBadgeColors =
    pdBadgeColors(
        tone,
        MaterialTheme.colorScheme,
        LocalPhoneDiaryExtendedColors.current,
    )

/**
 * One state said three ways at once: a shape, a glyph and a word.
 *
 * The row merges into a single accessibility node whose text is [label], so TalkBack
 * says "not on the phone yet" and not "triangle, warning, not on the phone yet". The
 * shape and the icon are decorative to the tree and load-bearing to the eye: they are
 * what makes the state survive colour blindness, a monochrome print and a
 * black-and-white screenshot, which is what WCAG 1.4.1 asks for.
 *
 * Not interactive, so it is a 24dp row rather than a 48dp target; the padding keeps
 * the text off the pill's edge at the theme's own 4dp step.
 */
@Composable
fun PdStatusBadge(
    label: String,
    modifier: Modifier = Modifier,
    tone: PdBadgeTone = PdBadgeTone.Neutral,
    icon: Int = tone.icon,
) {
    val colors = pdBadgeColors(tone)
    val shape = RoundedCornerShape(PhoneDiaryRadii.Pill)
    Row(
        modifier =
            modifier
                .heightIn(min = 24.dp)
                .background(colors.container, shape)
                .border(PhoneDiarySpacing.Hairline, colors.border, shape)
                .padding(horizontal = PhoneDiarySpacing.Sm, vertical = PhoneDiarySpacing.Xs)
                .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs),
    ) {
        Canvas(Modifier.size(7.dp)) { drawPdBadgeMark(tone.shape, colors.content) }
        Icon(
            painter = painterResource(icon),
            contentDescription = null,
            tint = colors.icon,
            modifier = Modifier.size(14.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = colors.content,
        )
    }
}

/** Font scale at or above which [PdEmptyState] stacks its illustration above the copy. */
const val PD_EMPTY_STATE_STACK_FONT_SCALE: Float = 1.5f

/** Minimum width for placing the 96dp illustration beside the copy in a horizontal Row. */
val PdEmptyStateNarrowWidth: Dp = 260.dp

/** Whether [PdEmptyState] should switch from a horizontal Row to a centered vertical Column. */
fun shouldStackEmptyState(
    fontScale: Float,
    availableWidth: Dp,
): Boolean = fontScale >= PD_EMPTY_STATE_STACK_FONT_SCALE || availableWidth < PdEmptyStateNarrowWidth

/**
 * An empty state: the spot illustration, then the sentence the page already said.
 *
 * The drawing is decorative (`contentDescription = null`), because the sentence
 * beside it is the actual message; a caption read aloud before it would be the same
 * fact twice. The illustration is one of the five generated `ill_pd_*` vectors, which
 * carry their colours as `@color/pd_ill_*` resources so the artwork follows the
 * system's light/dark answer like the rest of the screen.
 */
@Composable
fun PdEmptyState(
    illustration: Int,
    title: String,
    modifier: Modifier = Modifier,
    body: String? = null,
) {
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(
        modifier =
            modifier
                .heightIn(min = PhoneDiarySpacing.Xxxl)
                .padding(vertical = PhoneDiarySpacing.Sm),
    ) {
        val stacked = shouldStackEmptyState(fontScale = fontScale, availableWidth = maxWidth)
        val textAlign = if (stacked) TextAlign.Center else TextAlign.Start
        val artwork: @Composable () -> Unit = {
            Image(
                painter = painterResource(illustration),
                contentDescription = null,
                modifier = Modifier.width(96.dp),
            )
        }
        val copy: @Composable (Modifier, Alignment.Horizontal) -> Unit = { copyModifier, align ->
            Column(
                modifier = copyModifier,
                horizontalAlignment = align,
                verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Xs),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = textAlign,
                )
                if (body != null) {
                    Text(
                        text = body,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = textAlign,
                    )
                }
            }
        }
        if (stacked) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Md),
            ) {
                artwork()
                copy(Modifier.fillMaxWidth(), Alignment.CenterHorizontally)
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Lg),
            ) {
                artwork()
                copy(Modifier.weight(1f), Alignment.Start)
            }
        }
    }
}

/**
 * The badge's shape, filled at whatever size the caller asked for.
 *
 * A Canvas rather than an image so the shape is crisp at any density and carries the
 * label's own colour — the mark and the word are one ink, which is why the shape adds
 * no second contrast requirement to measure.
 *
 * Shared with `PdStatusBanner`: a banner is the same state vocabulary at page-header size,
 * and two drawings of "the triangle means look at this" would eventually disagree.
 */
fun DrawScope.drawPdBadgeMark(
    shape: PdBadgeShape,
    color: Color,
) {
    val mark = Path()
    val width = size.width
    val height = size.height
    when (shape) {
        PdBadgeShape.Circle -> mark.addOval(Rect(0f, 0f, width, height))
        PdBadgeShape.Square -> mark.addRect(Rect(0f, 0f, width, height))
        PdBadgeShape.Triangle -> {
            mark.moveTo(width / 2f, 0f)
            mark.lineTo(width, height)
            mark.lineTo(0f, height)
            mark.close()
        }
        PdBadgeShape.Diamond -> {
            mark.moveTo(width / 2f, 0f)
            mark.lineTo(width, height / 2f)
            mark.lineTo(width / 2f, height)
            mark.lineTo(0f, height / 2f)
            mark.close()
        }
        PdBadgeShape.Bar -> mark.addRect(Rect(0f, height * 0.25f, width, height * 0.75f))
    }
    drawPath(mark, color)
}
