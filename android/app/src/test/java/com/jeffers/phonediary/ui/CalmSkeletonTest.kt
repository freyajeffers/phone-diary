package com.jeffers.phonediary.ui

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The skeleton: shimmerless, still when asked, and honest about what it is.
 *
 * Two claims are worth holding in a JVM test. The first is that the placeholder never draws
 * a moving band — a shimmer is a moving light, which is exactly what a motion-sensitive
 * reader asked not to see, and a later "nicer" skeleton would be the way it came back. The
 * second is the reduced-motion answer: a still block at a shade between the breath's ends,
 * rather than the dim end (which reads as disabled) or no block at all (which leaves the
 * layout jumping when the content arrives).
 */
class CalmSkeletonTest {
    private val skeleton = codeOnly(mainSource("java/com/jeffers/phonediary/ui/CalmSkeleton.kt"))

    @Test
    fun `a still block rests between the breath's ends`() {
        val still = skeletonAlpha(reduced = true, breath = 0f)
        assertEquals(PD_SKELETON_RESTING, still, 0f)
        assertTrue("a still block is not the dim end", still > PD_SKELETON_DIM)
        assertTrue("a still block is not the bright end", still < PD_SKELETON_LIT)
    }

    @Test
    fun `the breath runs between the two shades and never past them`() {
        assertEquals(PD_SKELETON_DIM, skeletonAlpha(reduced = false, breath = 0f), 0.001f)
        assertEquals(PD_SKELETON_LIT, skeletonAlpha(reduced = false, breath = 1f), 0.001f)
        assertEquals(
            "an animation that overshoots once must not paint brighter than the content",
            PD_SKELETON_LIT,
            skeletonAlpha(reduced = false, breath = 2f),
            0.001f,
        )
        assertEquals(PD_SKELETON_DIM, skeletonAlpha(reduced = false, breath = -1f), 0.001f)
    }

    @Test
    fun `the breath is visible but never reads as the content itself`() {
        assertTrue("a breath nobody can see is not a placeholder", PD_SKELETON_LIT - PD_SKELETON_DIM >= 0.2f)
        assertTrue("a block at full opacity would read as the content", PD_SKELETON_LIT < 0.9f)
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
    fun `the block is shimmerless`() {
        listOf("shimmer", "Brush.", "linearGradient", "radialGradient", "sweepGradient", "translate").forEach { forbidden ->
            assertFalse(
                "a skeleton must not draw a moving band: found $forbidden",
                skeleton.contains(forbidden, ignoreCase = true),
            )
        }
        assertTrue(
            "the only motion is an opacity breath",
            skeleton.contains("animateFloat(") &&
                skeleton.contains("RepeatMode.Reverse") &&
                skeleton.contains("MotionTokens.SKELETON_BREATH"),
        )
    }

    @Test
    fun `a still block does not start an infinite animation at all`() {
        assertTrue(
            "the reduced branch returns before the transition is remembered",
            skeleton.contains("if (reduced)") &&
                skeleton.contains("skeletonAlpha(reduced = true, breath = 0f)") &&
                skeleton.indexOf("skeletonAlpha(reduced = true") < skeleton.indexOf("rememberInfiniteTransition("),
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
