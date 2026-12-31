package com.jeffers.phonediary.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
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
// It deliberately stays still: the shape of the content communicates that the layout is
// reserved without adding a moving highlight to a page that is already asking someone to wait.
// A reduced-motion preference is still read by the primitive so the static choice remains an
// explicit part of the motion contract.
//
// The block is also honest about what it knows. It is cleared from the accessibility tree
// by default, because six grey bars read aloud are six interruptions saying nothing; the
// caller passes the one sentence that is worth hearing (`label`) and the group announces
// that instead. Colour comes from the theme's own surface roles, so all five modes and both
// high-contrast modes get a placeholder that is separate from the card without a literal.

/** The single resting alpha used by the static placeholder in every motion mode. */
const val PD_SKELETON_RESTING: Float = 0.62f

/** The most lines a placeholder will draw before it stops being a placeholder. */
const val PD_SKELETON_MAX_LINES: Int = 6

/** A line's height, in type units so it grows with the reader's font scale. */
val PD_SKELETON_LINE: TextUnit = 12.sp

/** The shorter final bar that makes the placeholder read as a paragraph. */
private const val PD_SKELETON_LAST_LINE: Float = 0.62f

/**
 * Resolves the placeholder alpha without starting any motion.
 *
 * Split out of the composable so the static contract can be measured by a JVM test. Both
 * branches intentionally return the same theme-independent alpha: reduced motion is not a
 * special animated path, and the normal path must not acquire a pulse by accident.
 */
fun skeletonAlpha(reduced: Boolean): Float =
    if (reduced) {
        PD_SKELETON_RESTING
    } else {
        PD_SKELETON_RESTING
    }

/**
 * The width fractions of a placeholder's lines.
 *
 * A block of equal bars reads as a table rather than as text, so the last line is shorter —
 * the shape a paragraph actually has. [lines] is clamped to
 * [PD_SKELETON_MAX_LINES]: past that the placeholder is longer than the content it is
 * standing in for, and a spinner would have been the honest control.
 */
fun skeletonSegmentFractions(lines: Int): List<Float> {
    val count = lines.coerceIn(1, PD_SKELETON_MAX_LINES)
    return List(count) { index ->
        if (index == count - 1 && count > 1) PD_SKELETON_LAST_LINE else 1f
    }
}

/**
 * A static placeholder for content that has not arrived yet.
 *
 * Draws [lines] rounded bars from the theme's neutral surface role. [label] is the one
 * sentence the group says when it is focused — pass it when the placeholder replaces something
 * a person is waiting for ("Reading the phone's management state"), and leave it null when the
 * surrounding card already says so, in which case the placeholder is decoration and is cleared
 * from the tree.
 */
@Composable
fun CalmSkeleton(
    modifier: Modifier = Modifier,
    lines: Int = 3,
    label: String? = null,
) {
    val reduced = LocalReducedMotion.current
    val fractions = skeletonSegmentFractions(lines)
    val alpha = skeletonAlpha(reduced)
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
