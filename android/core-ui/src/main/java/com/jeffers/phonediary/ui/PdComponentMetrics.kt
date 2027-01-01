package com.jeffers.phonediary.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

// The component kit's numbers, and the arithmetic over them.
//
// These live beside the composables rather than inside them for two reasons the rest of
// this repository already follows: a measurement stated once cannot be re-invented at the
// seventh call site, and a decision written as a plain function can be measured by a JVM
// test even though there is no Compose test runtime here to render it. The file is named
// after the object rather than after the kit so that detekt's MatchingDeclarationName sees
// one declaration with one name.
//
// Nothing in this file names a colour. The kit's colours come from `MaterialTheme` and the
// extended roles, so W02-19's five modes arrive without a second palette to keep in step.

/**
 * The measurements the kit is built on.
 *
 * Two of them are the plan's, not a preference: a consent card is 56dp rather than the
 * 48dp floor, and a limit bar is 8dp thick. The rest scale from the theme's own 4dp grid.
 */
object PdComponentMetrics {
    /**
     * A consent card's floor: one step above a control's.
     *
     * 48dp is the floor for a target a thumb has to hit. Consent is a different kind of
     * decision — it is read, considered, and then pressed, sometimes by someone holding the
     * phone in one hand while a child reads over their shoulder — so the card that asks for
     * it is given the taller of the two numbers the plan names.
     */
    val ConsentCardHeight: Dp = 56.dp

    /** The limit bar's thickness: thick enough to read at arm's length, thin enough to stay a bar. */
    val BarHeight: Dp = 8.dp

    /** The check a consent card draws where a tick would otherwise be a coloured dot. */
    val CheckSize: Dp = 24.dp

    /** The badge's silhouette, at the size five shapes stay five shapes. */
    val MarkSize: Dp = 7.dp

    /** The semantic glyph beside a silhouette: large enough to be named by eye. */
    val GlyphSize: Dp = 20.dp

    /** The spinner a busy button shows beside its sentence. */
    val SpinnerSize: Dp = 16.dp

    /** The spinner's stroke: a ring, not a disc, at the size above. */
    val SpinnerStroke: Dp = 2.dp
}

/** The share of the check's stroke that the short arm takes. */
const val PD_CHECK_FIRST_ARM: Float = 0.4f

/**
 * The width below which a limit row stacks its badge under the sentence, in dp of text.
 *
 * Multiplied by the reader's font scale before the comparison, so the row asks how many of
 * its own type sizes it is wide rather than how many pixels the screen happens to have: at
 * 100% this is narrower than any phone the app draws on (nothing stacks), and at 200% it is
 * wider than all of them (the badge and the sentence stop sharing a line, which is exactly
 * where sharing left the sentence four characters wide).
 */
val PD_LIMIT_ROW_INLINE_WIDTH = 208.dp

/**
 * How long an animation should run, given the platform's animator duration scale.
 *
 * Android's *Settings > Developer options > Animator duration scale* multiplies every
 * animation, and a scale of zero means "do not animate" — it is how a person who is
 * motion-sensitive, vestibular-disordered or simply impatient uses the phone. Reading the
 * scale and multiplying the kit's own duration is the difference between honouring that
 * choice and animating anyway because the composable only ever asked for 180ms.
 *
 * A scale of zero or below means "do not animate", which is the setting's own meaning and
 * is answered with a duration of zero rather than a skipped animation: the composable still
 * targets its final value, it simply arrives there on the first frame. A negative scale is
 * not something Android writes, and treating it as "off" is the safe reading — the failure
 * mode of drawing a tick immediately is a tick that is there, and the failure mode of
 * ignoring the setting is a control that moves for someone who asked it not to. Pure, so the
 * arithmetic is tested without a settings provider.
 */
fun pdMotionDuration(
    baseMillis: Int,
    durationScale: Float,
): Int {
    if (durationScale <= 0f || baseMillis <= 0) return 0
    return (baseMillis * durationScale).roundToInt()
}

/**
 * The live-region mode a tone maps to, for a callout that appears in answer to an action.
 *
 * The tone is the badge's tone, so a message cannot be drawn as an amber note and announced
 * as an interruption, or the other way round: warning and failure interrupt, everything
 * else waits its turn. A callout that is standing guidance rather than an answer is not a
 * live region at all, which is why the caller decides *whether* to announce and the tone
 * decides *how*.
 */
fun pdLiveRegion(tone: PdBadgeTone): LiveRegionMode =
    when (tone) {
        PdBadgeTone.Warn, PdBadgeTone.Bad -> LiveRegionMode.Assertive
        PdBadgeTone.Ok, PdBadgeTone.Active, PdBadgeTone.Neutral -> LiveRegionMode.Polite
    }

/**
 * The check a consent card draws, stroke by stroke, at [progress] from zero to one.
 *
 * The short arm is drawn first and the long arm after it, so a half-finished check reads as
 * a pen that has started rather than as a shape that is fading in. Each arm is a line with
 * round caps; drawing the second arm only once the first is complete is what keeps the two
 * from appearing as a single bent smear at low progress.
 *
 * A `DrawScope` function rather than an image, so the tick sharpens at any density and takes
 * the card's own colour.
 */
internal fun DrawScope.drawPdCheckmark(
    progress: Float,
    color: Color,
) {
    if (progress <= 0f) return
    val width = size.minDimension * 0.14f
    val start = Offset(size.width * 0.14f, size.height * 0.55f)
    val pivot = Offset(size.width * 0.40f, size.height * 0.80f)
    val tip = Offset(size.width * 0.86f, size.height * 0.22f)
    val firstArm = (progress / PD_CHECK_FIRST_ARM).coerceIn(0f, 1f)
    drawLine(color, start, lerp(start, pivot, firstArm), strokeWidth = width, cap = StrokeCap.Round)
    if (progress > PD_CHECK_FIRST_ARM) {
        val secondArm = ((progress - PD_CHECK_FIRST_ARM) / (1f - PD_CHECK_FIRST_ARM)).coerceIn(0f, 1f)
        drawLine(color, pivot, lerp(pivot, tip, secondArm), strokeWidth = width, cap = StrokeCap.Round)
    }
}
