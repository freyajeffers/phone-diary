package com.jeffers.phonediary.ui

import androidx.compose.ui.unit.dp
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W10-02: the window is measured once and classified in Material 3's own buckets.
 *
 * The buckets are asserted at their boundaries rather than in the middle, because the
 * boundaries are the only part anybody can get wrong: 599/600 and 839/840 are one dp apart
 * and decide whether a tablet gets one column or two. 1,200dp and 1,600dp are the same kind
 * of test for desktop windows.
 */
class WindowSizeTest {
    @Test
    fun `a phone is compact and a large phone is medium`() {
        assertEquals(PdWindowSizeClass.COMPACT, pdWindowSizeClass(320.dp))
        assertEquals(PdWindowSizeClass.COMPACT, pdWindowSizeClass(360.dp))
        assertEquals(PdWindowSizeClass.COMPACT, pdWindowSizeClass(599.dp))
        assertEquals(PdWindowSizeClass.MEDIUM, pdWindowSizeClass(600.dp))
        assertEquals(PdWindowSizeClass.MEDIUM, pdWindowSizeClass(839.dp))
    }

    @Test
    fun `an unfolded foldable or a tablet is expanded`() {
        assertEquals(PdWindowSizeClass.EXPANDED, pdWindowSizeClass(840.dp))
        assertEquals(PdWindowSizeClass.EXPANDED, pdWindowSizeClass(1024.dp))
        assertEquals(PdWindowSizeClass.LARGE, pdWindowSizeClass(1200.dp))
        assertEquals(PdWindowSizeClass.EXTRA_LARGE, pdWindowSizeClass(1600.dp))
    }

    @Test
    fun `two columns arrive at the expanded boundary and not before`() {
        assertFalse(PdWindowSizeClass.COMPACT.holdsTwoColumns)
        assertFalse(PdWindowSizeClass.MEDIUM.holdsTwoColumns)
        assertTrue(PdWindowSizeClass.EXPANDED.holdsTwoColumns)
        assertTrue(PdWindowSizeClass.LARGE.holdsTwoColumns)
        assertTrue(PdWindowSizeClass.EXTRA_LARGE.holdsTwoColumns)
        assertEquals(1, pdCardColumns(PdWindowSizeClass.MEDIUM))
        assertEquals(2, pdCardColumns(PdWindowSizeClass.EXPANDED))
        // A third column is a content decision, not a space one: the widest thing the app
        // draws is a sentence about remaining time.
        assertEquals(2, pdCardColumns(PdWindowSizeClass.EXTRA_LARGE))
    }

    @Test
    fun `the page keeps the phone's measure until the window is expanded`() {
        assertEquals("a phone keeps its whole width", 360f, pdPageWidth(360.dp).value, 0f)
        assertEquals("a medium window still reads at 600dp", 600f, pdPageWidth(700.dp).value, 0f)
        assertEquals("an expanded window reads at 720dp", 720f, pdPageWidth(1024.dp).value, 0f)
        assertEquals("the expanded boundary itself reads at 720dp", 720f, pdPageWidth(840.dp).value, 0f)
        assertEquals("an empty window is not a width to invent", 0f, pdPageWidth(0.dp).value, 0f)
    }

    @Test
    fun `the page never exceeds the window`() {
        for (width in 0..2400 step 40) {
            val page = pdPageWidth(width.dp).value
            assertTrue("at $width the page ($page) is wider than the window", page <= width.toFloat())
        }
    }

    @Test
    fun `the named bucket is honoured over the measurement`() {
        // A caller that measured the window itself (a split screen inside a tablet) must be
        // able to say so; the default argument is a convenience, not a re-measurement.
        assertEquals(600f, pdPageWidth(1024.dp, PdWindowSizeClass.MEDIUM).value, 0f)
        assertEquals(720f, pdPageWidth(1024.dp, PdWindowSizeClass.EXPANDED).value, 0f)
    }

    @Test
    fun `the frame provides the bucket it measured`() {
        // Source contract: the composition local is only useful if the one composable that
        // measures the window is the one that installs it, and a screen added later reads it
        // rather than re-measuring the same constraint.
        val layout = mainSource("java/com/jeffers/phonediary/ui/ResponsiveLayout.kt")
        val frame = functionBody(layout, "fun PdResponsiveFrame(")
        assertTrue(
            "the frame classifies its own maxWidth",
            frame.contains("val sizeClass = pdWindowSizeClass(maxWidth)"),
        )
        assertTrue(
            "the frame provides the composition local",
            frame.contains("CompositionLocalProvider(LocalPdWindowSizeClass provides sizeClass)"),
        )
        assertTrue(
            "the column comes from the classified bucket",
            frame.contains(".width(pdPageWidth(maxWidth, sizeClass))"),
        )
    }

    @Test
    fun `the card wall takes its column count from the window`() {
        val size = mainSource("java/com/jeffers/phonediary/ui/PdWindowSizeClass.kt")
        val columns = functionBody(size, "fun PdCardColumns(")
        assertTrue(
            "the column count is the window's, not the caller's",
            columns.contains("maxItemsInEachRow = pdCardColumns(LocalPdWindowSizeClass.current)"),
        )
        assertFalse(
            "a caller cannot pass a column count that disagrees with the window",
            columns.contains("columns: Int"),
        )
    }
}
