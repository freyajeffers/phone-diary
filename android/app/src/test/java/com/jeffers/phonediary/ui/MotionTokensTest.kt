package com.jeffers.phonediary.ui

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The motion vocabulary: three lengths, one instant answer, and the setting that decides.
 *
 * The arithmetic is plain Kotlin because the decision is the thing worth holding: a person
 * who turned animations off must get the end state immediately, and a person who merely
 * slowed them down must get a slower animation rather than none. What cannot be checked
 * here is how a transition looks; `PhoneDiaryVisualMatrixTest` renders the surfaces, and the
 * source contract at the bottom keeps a second settings read from appearing in a screen.
 */
class MotionTokensTest {
    private val appSurface = codeOnly(mainSource("java/com/jeffers/phonediary/ui/AppSurface.kt"))
    private val motion = codeOnly(mainSource("java/com/jeffers/phonediary/ui/MotionTokens.kt"))
    private val uiSources =
        listOf(
            "PhoneDiaryComponents.kt",
            "PhoneDiaryBadges.kt",
            "LimitsSummary.kt",
            "LimitsSection.kt",
        ).associateWith { name ->
            val path = if (name == "LimitsSection.kt") "guard" else "ui"
            codeOnly(mainSource("java/com/jeffers/phonediary/$path/$name"))
        }

    @Test
    fun `the three lengths are the plan's, and instant is not a fourth`() {
        assertEquals(0, MotionTokens.INSTANT)
        assertEquals(120, MotionTokens.FAST)
        assertEquals(200, MotionTokens.BASE)
        assertEquals(280, MotionTokens.SLOW)
        assertTrue(
            "a fast answer must be shorter than a surface arriving, which must be shorter than a section",
            MotionTokens.FAST < MotionTokens.BASE && MotionTokens.BASE < MotionTokens.SLOW,
        )
    }

    @Test
    fun `a skeleton breathes far more slowly than any transition`() {
        assertTrue(
            "a placeholder that pulses at transition speed reads as a progress bar that is nearly done",
            MotionTokens.SKELETON_BREATH >= 4 * MotionTokens.SLOW,
        )
    }

    @Test
    fun `an animator scale of zero is the platform's request for no motion`() {
        assertTrue(reducedMotion(0f))
        assertTrue("a negative scale is not something Android writes; treat it as off", reducedMotion(-1f))
        assertFalse("half speed is still motion", reducedMotion(0.5f))
        assertFalse("normal speed is motion", reducedMotion(1f))
    }

    @Test
    fun `every token collapses to zero when animations are off`() {
        listOf(MotionTokens.FAST, MotionTokens.BASE, MotionTokens.SLOW).forEach { token ->
            assertEquals("$token must not survive a zero scale", 0, pdMotionDuration(token, 0f))
        }
    }

    @Test
    fun `a slower setting slows the token rather than removing it`() {
        assertEquals(240, pdMotionDuration(MotionTokens.FAST, 2f))
        assertEquals(560, pdMotionDuration(MotionTokens.SLOW, 2f))
    }

    @Test
    fun `the window resolves the setting once, for everything drawn inside it`() {
        assertTrue(
            "AppSurface is the one entry point every screen is drawn through",
            appSurface.contains("PdMotionProvider {") && appSurface.contains("PdResponsiveFrame(content = content)"),
        )
        assertTrue("the provider reads the platform's own scale", motion.contains("Settings.Global.ANIMATOR_DURATION_SCALE"))
        assertTrue(
            "and publishes both the scale and the boolean its consumers need",
            motion.contains("LocalMotionScale provides scale") &&
                motion.contains("LocalReducedMotion provides reducedMotion(scale)"),
        )
    }

    @Test
    fun `no other UI file reads the animator scale for itself`() {
        uiSources.forEach { (name, source) ->
            assertFalse(
                "$name must use LocalMotionScale rather than a second settings read",
                source.contains("ANIMATOR_DURATION_SCALE") || source.contains("Settings.Global.getFloat"),
            )
        }
    }

    @Test
    fun `a missing settings provider is read as normal speed, not as permission to skip motion`() {
        assertTrue(
            "the read must fall back to 1f rather than to zero",
            motion.contains("getOrDefault(1f)") && motion.contains("runCatching"),
        )
    }
}
