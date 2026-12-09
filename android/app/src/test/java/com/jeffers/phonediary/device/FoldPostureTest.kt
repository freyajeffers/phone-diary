package com.jeffers.phonediary.device

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * W10-02: the posture a foldable reports, decided without a hinge.
 *
 * A `FoldingFeature` cannot be constructed in a JVM test, so the rule takes its three facts
 * instead. That is not a testing convenience smuggled into production code — the rule is
 * the thing that can be wrong, and every ambiguous case here (a crease that occludes
 * nothing, a fold the window does not span, a hinge reported with no fold in the window)
 * has an answer that a reviewer should be able to read in one place.
 */
class FoldPostureTest {
    private val horizontalHalfOpen = Fold(horizontal = true, halfOpened = true, separating = true)
    private val verticalHalfOpen = Fold(horizontal = false, halfOpened = true, separating = true)
    private val flatVertical = Fold(horizontal = false, halfOpened = false, separating = true)
    private val nonSeparatingCrease = Fold(horizontal = false, halfOpened = false, separating = false)

    @Test
    fun `a slab is not folded`() {
        assertEquals(PdPosture.NOT_FOLDABLE, FoldPosture.classify(emptyList(), hingeCapable = false))
    }

    @Test
    fun `a hinge with no fold in this window is the outer screen`() {
        assertEquals(PdPosture.FOLDED, FoldPosture.classify(emptyList(), hingeCapable = true))
    }

    @Test
    fun `a half-open horizontal fold is a tabletop`() {
        assertEquals(PdPosture.TABLETOP, FoldPosture.classify(listOf(horizontalHalfOpen), hingeCapable = true))
    }

    @Test
    fun `a half-open vertical fold is a book`() {
        assertEquals(PdPosture.BOOK, FoldPosture.classify(listOf(verticalHalfOpen), hingeCapable = true))
    }

    @Test
    fun `an open fold is an unfolded display`() {
        assertEquals(PdPosture.UNFOLDED_FLAT, FoldPosture.classify(listOf(flatVertical), hingeCapable = true))
    }

    @Test
    fun `a crease that occludes nothing is still the state the window is in`() {
        // Some panels report a fold that does not separate the window; the window is one
        // surface and must not be called folded on the strength of a crease.
        assertEquals(
            PdPosture.UNFOLDED_FLAT,
            FoldPosture.classify(listOf(flatVertical, nonSeparatingCrease), hingeCapable = true),
        )
    }

    @Test
    fun `the separating fold decides when a window has more than one`() {
        // A book-shaped device can report the outer display's own edges as features as
        // well; the one that separates the window is the posture.
        assertEquals(
            PdPosture.TABLETOP,
            FoldPosture.classify(listOf(nonSeparatingCrease, horizontalHalfOpen), hingeCapable = true),
        )
    }

    @Test
    fun `the four plan postures plus a slab and an unknown are all the vocabulary`() {
        assertEquals(
            listOf("folded", "unfolded_flat", "tabletop", "book", "not_foldable", "unknown"),
            PdPosture.entries.map { it.wireValue },
        )
    }
}
