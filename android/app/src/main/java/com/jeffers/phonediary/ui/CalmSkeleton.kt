package com.jeffers.phonediary.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp

// The placeholder a screen draws while it is reading something it cannot draw yet.
//
// Deliberately *shimmerless*. The familiar skeleton — a bright band sweeping across grey
// bars — is a moving light on a page that is already asking a waiting person to be calm,
// and for a reader with a vestibular disorder it is the only thing on the screen that
// moves. What this draws instead is the shape of the content, breathing slowly between two
// opacities: no gradient, no sweep, no travel. At the pace it uses (1,600ms a breath) it
// reads as "still arriving" rather than "nearly done", which is the honest claim while a
// device is answering.
//
// The block is also honest about what it knows. It is cleared from the accessibility tree
// by default, because six grey bars read aloud are six interruptions saying nothing; the
// caller passes the one sentence that is worth hearing (`label`) and the group announces
// that instead. Colour comes from the theme's own surface roles, so all five modes and both
// high-contrast modes get a placeholder that is separate from the card without a literal.

/** The dimmest and brightest a breathing block gets: a change in shade, not a flash. */
internal const val PD_SKELETON_DIM: Float = 0.45f

/** The other end of the breath. Below 0.8 so the block never reads as the content itself. */
internal const val PD_SKELETON_LIT: Float = 0.80f

/** Where a still block rests: the middle of the breath, so reduced motion is not the dim end. */
internal const val PD_SKELETON_RESTING: Float = 0.62f

/** The most lines a placeholder will draw before it stops being a placeholder. */
internal const val PD_SKELETON_MAX_LINES: Int = 6

/** A line's height, in type units so it grows with the reader's font scale. */
internal val PD_SKELETON_LINE: TextUnit = 12.sp

/** The fill a still block takes when the theme's own placeholder colour is too strong. */
private const val PD_SKELETON_LAST_LINE: Float = 0.62f

/**
 * How opaque a block is, given the reader's motion preference and the breath's phase.
 *
 * Split out of the composable so the arithmetic can be measured by a JVM test: there is no
 * Compose runtime in the ordinary suite, and a placeholder that flashes or that vanishes
 * under reduced motion is a defect no source-level assertion would catch. [breath] is the
 * animated phase in `0..1`; a value outside that range is clamped rather than trusted,
 * because it arrives from an animation and an animation that overshoots once should not
 * paint a bar brighter than the content it stands in for.
 */
internal fun skeletonAlpha(
    reduced: Boolean,
    breath: Float,
): Float =
    if (reduced) {
        PD_SKELETON_RESTING
    } else {
        PD_SKELETON_DIM + (PD_SKELETON_LIT - PD_SKELETON_DIM) * breath.coerceIn(0f, 1f)
    }

/**
 * The width fractions of a placeholder's lines.
 *
 * A block of equal bars reads as a table rather than as text, so the last line is shorter —
 * the shape a paragraph actually has. [lines] is clamped to
 * [PD_SKELETON_MAX_LINES]: past that the placeholder is longer than the content it is
 * standing in for, and a spinner would have been the honest control.
 */
internal fun skeletonSegmentFractions(lines: Int): List<Float> {
    val count = lines.coerceIn(1, PD_SKELETON_MAX_LINES)
    return List(count) { index ->
        if (index == count - 1 && count > 1) PD_SKELETON_LAST_LINE else 1f
    }
}

/**
 * A placeholder for content that has not arrived yet.
 *
 * Draws [lines] rounded bars without any sweep, shimmer or travel; the only motion is a
 * slow opacity breath, and a reader whose animator duration scale is zero gets a still
 * block instead of a zero-length animation. [label] is the one sentence the group says when
 * it is focused — pass it when the placeholder replaces something a person is waiting for
 * ("Reading the phone's management state"), and leave it null when the surrounding card
 * already says so, in which case the placeholder is decoration and is cleared from the tree.
 */
@Composable
fun CalmSkeleton(
    modifier: Modifier = Modifier,
    lines: Int = 3,
    label: String? = null,
) {
    val reduced = LocalReducedMotion.current
    val fractions = skeletonSegmentFractions(lines)
    val alpha =
        if (reduced) {
            skeletonAlpha(reduced = true, breath = 0f)
        } else {
            val transition = rememberInfiniteTransition(label = "calm-skeleton")
            val breath by
                transition.animateFloat(
                    initialValue = 0f,
                    targetValue = 1f,
                    animationSpec =
                        infiniteRepeatable(
                            animation =
                                tween(
                                    durationMillis = MotionTokens.SKELETON_BREATH,
                                    easing = LinearEasing,
                                ),
                            repeatMode = RepeatMode.Reverse,
                        ),
                    label = "calm-skeleton-breath",
                )
            skeletonAlpha(reduced = false, breath = breath)
        }
    val height = with(LocalDensity.current) { PD_SKELETON_LINE.toDp() }
    val shape = RoundedCornerShape(PhoneDiaryRadii.Sm)
    val fill = MaterialTheme.colorScheme.surfaceContainerHighest

    Column(
        modifier =
            if (label == null) {
                modifier.clearAndSetSemantics {}
            } else {
                modifier.semantics(mergeDescendants = true) { contentDescription = label }
            },
        verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm),
    ) {
        fractions.forEach { fraction ->
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth(fraction)
                        .height(height)
                        .alpha(alpha)
                        .background(fill, shape)
                        .clearAndSetSemantics {},
            )
        }
    }
}
