package com.jeffers.phonediary.ui

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The skeleton is a shared, theme-aware shape with one calm, static visual state.
 *
 * These source-level tests keep motion regressions out of the placeholder: no future refresh
 * should quietly reintroduce a moving band, a looping transition, or a reduced-motion-only
 * escape hatch that still animates on the normal path.
 */
class CalmSkeletonTest {
    private val skeleton = codeOnly(mainSource("java/com/jeffers/phonediary/ui/CalmSkeleton.kt"))

    @Test
    fun `a still block uses the resting shade`() {
        val still = skeletonAlpha(reduced = true)
        assertEquals(PD_SKELETON_RESTING, still, 0f)
    }

    @Test
    fun `normal motion keeps the placeholder at its static resting shade`() {
        assertEquals(
            "the calm placeholder does not pulse when motion is allowed",
            PD_SKELETON_RESTING,
            skeletonAlpha(reduced = false),
            0f,
        )
    }

    @Test
    fun `reduced motion keeps the placeholder at its static resting shade`() {
        assertEquals(PD_SKELETON_RESTING, skeletonAlpha(reduced = true), 0f)
    }

    @Test
    fun `a paragraph's shape, not a table's`() {
        assertEquals(listOf(1f), skeletonSegmentFractions(1))
        assertEquals(listOf(1f, 1f, 0.62f), skeletonSegmentFractions(3))
        assertEquals("the last line is the short one", 0.62f, skeletonSegmentFractions(6).last(), 0f)
    }

    @Test
    fun `a placeholder never grows longer than the content it stands in for`() {
        assertEquals(PD_SKELETON_MAX_LINES, skeletonSegmentFractions(50).size)
        assertEquals("zero lines is still one bar rather than nothing", 1, skeletonSegmentFractions(0).size)
        assertEquals(1, skeletonSegmentFractions(-3).size)
    }

    @Test
    fun `the block is shimmerless and has no looping transition`() {
        listOf(
            "shimmer",
            "Brush.",
            "linearGradient",
            "radialGradient",
            "sweepGradient",
            "translate",
            "rememberInfiniteTransition",
            "infiniteRepeatable",
            "animateFloat(",
            "tween(",
            "LinearEasing",
            "MotionTokens.SKELETON_BREATH",
        ).forEach { forbidden ->
            assertFalse(
                "a skeleton must remain a static neutral shape: found $forbidden",
                skeleton.contains(forbidden, ignoreCase = true),
            )
        }
        assertTrue("the reduced-motion local is part of the shared primitive", skeleton.contains("LocalReducedMotion.current"))
        assertTrue("the placeholder uses the theme surface role", skeleton.contains("surfaceContainerHighest"))
    }

    @Test
    fun `normal and reduced motion resolve to the same static alpha`() {
        assertEquals(
            skeletonAlpha(reduced = true),
            skeletonAlpha(reduced = false),
            0f,
        )
    }

    @Test
    fun `six grey bars are not six announcements`() {
        assertTrue(
            "the bars are cleared from the tree",
            skeleton.contains("clearAndSetSemantics"),
        )
        assertTrue(
            "and the group speaks only the one sentence the caller passed",
            skeleton.contains("semantics(mergeDescendants = true) { contentDescription = label }"),
        )
    }

    @Test
    fun `a line grows with the reader's font scale`() {
        assertTrue(
            "the bar is measured in type units, not dp, so a 200% reader gets a 200% placeholder",
            skeleton.contains("PD_SKELETON_LINE: TextUnit = 12.sp") && skeleton.contains("PD_SKELETON_LINE.toDp()"),
        )
    }
}
