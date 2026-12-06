package com.jeffers.phonediary.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The bar a child reads at a glance, and the value a screen reader reads in its place.
 *
 * The ratio is the whole point of this file. A bar that measured *use* would sit at one
 * third beside a sentence that says "20 of 30 min left today", and both are on screen at
 * once — so `remainingFraction` and [LimitsSummary.progress] are checked against the same
 * numbers the sentence is built from, including the two cases that used to have no good
 * answer: a budget already overspent, and no budget at all.
 *
 * The Compose wiring has no renderer in this repository — there is no Robolectric and no
 * screenshot test — so the last three tests read the source, the way `PhoneDiaryThemeTest`
 * and `WindowThemeTest` read the resource files they can reach. They can prove the bar is
 * the Material 3 one, with round caps and the progress attached to the merged row; they
 * cannot prove what TalkBack says, which is why the announced value is a pure function and
 * a test of its own.
 */
class LimitsProgressTest {
    private fun listed(
        budget: Int = 1800,
        used: Int = 0,
        bonus: Int = 0,
        installed: Boolean = true,
        effectiveBudget: Int = budget,
    ): LimitRow =
        LimitsSummary
            .rows(
                rules = mapOf("com.example.app" to budget),
                usedSeconds = { used },
                label = { "Example" },
                installed = { installed },
                budgetSeconds = { effectiveBudget },
                bonusSeconds = { bonus },
            ).single()

    @Test
    fun `a fresh budget is a full bar`() {
        assertEquals(1f, listed().remainingFraction, 0f)
    }

    @Test
    fun `a third used leaves two thirds of the bar`() {
        assertEquals(2f / 3f, listed(used = 600).remainingFraction, 0.000001f)
    }

    @Test
    fun `a spent budget is an empty bar`() {
        val spent = listed(used = 1800)
        assertEquals(0f, spent.remainingFraction, 0f)
        assertTrue(spent.isSpent)
    }

    @Test
    fun `overspending cannot draw a negative bar`() {
        assertEquals(0f, listed(used = 9000).remainingFraction, 0f)
    }

    @Test
    fun `one second left is still a sliver rather than an empty bar`() {
        // The sentence rounds this up to "1 of 30 min left today", so the bar must not
        // already be empty: the two would disagree at exactly the moment that matters.
        assertTrue(listed(used = 1799).remainingFraction > 0f)
    }

    @Test
    fun `a row with no budget draws nothing rather than dividing by zero`() {
        assertEquals(0f, listed(effectiveBudget = 0).remainingFraction, 0f)
    }

    @Test
    fun `the announcement counts what is left, not what is used`() {
        val progress = LimitsSummary.progress(listed(used = 600))
        assertEquals(1200f, progress.current, 0f)
        assertEquals(0f..1800f, progress.range)
        assertEquals(0, progress.steps)
    }

    @Test
    fun `a spent budget announces nothing left, never a negative number`() {
        assertEquals(0f, LimitsSummary.progress(listed(used = 5000)).current, 0f)
    }

    @Test
    fun `a row with no budget still gets a range the value fits inside`() {
        val progress = LimitsSummary.progress(listed(effectiveBudget = 0))
        assertEquals(0f, progress.current, 0f)
        assertEquals(0f..1f, progress.range)
    }

    @Test
    fun `a grant is carried on the row so the screen can say where the time came from`() {
        val granted = listed(used = 600, bonus = 900, effectiveBudget = 2700)
        assertEquals(900, granted.bonusSeconds)
        assertEquals(2100f / 2700f, granted.remainingFraction, 0.000001f)
        assertEquals(0, listed().bonusSeconds)
    }

    @Test
    fun `a negative grant cannot become bonus time on screen`() {
        assertEquals(0, listed(bonus = -60).bonusSeconds)
    }

    @Test
    fun `the grant explains a larger bar without changing the sentence`() {
        // The row the child reads is unchanged: the effective budget is still what the
        // sentence counts, and the grant note sits under it as an explanation.
        val granted = listed(used = 600, bonus = 900, effectiveBudget = 2700)
        assertEquals("35 of 45 min left today", LimitsSummary.sentence(granted))
    }

    @Test
    fun `a removed app has no remaining time for a bar to draw`() {
        val removed = listed(used = 600, installed = false)
        assertEquals("This limit no longer applies — the app was removed", LimitsSummary.sentence(removed))
    }

    @Test
    fun `the limits screen draws the Material 3 bar with rounded caps`() {
        val source = limitsSectionSource()
        assertTrue(
            "the row should use the Material 3 LinearProgressIndicator",
            source.contains("LinearProgressIndicator("),
        )
        assertTrue(
            "the bar should take its share from the fraction the screen computed",
            source.contains("progress = { fraction }"),
        )
        assertTrue(
            "the bar's caps should be round, not the platform's default",
            source.contains("strokeCap = StrokeCap.Round"),
        )
    }

    @Test
    fun `the row is one TalkBack stop carrying its progress`() {
        val source = limitsSectionSource()
        assertTrue(
            "label, sentence and bar should be a single merged node",
            source.contains("mergeDescendants = true"),
        )
        assertTrue(
            "the screen computes the announced range once, from the same row it draws",
            source.contains("announced = if (row.isInstalled) LimitsSummary.progress(row) else null"),
        )
        assertTrue(
            "the merged node announces the same value the bar draws",
            source.contains("progressBarRangeInfo = range"),
        )
    }

    @Test
    fun `the sentence is set in tabular figures so a countdown does not jitter`() {
        assertTrue(
            "every number a child watches tick down should have a fixed width",
            limitsSectionSource().contains("fontFeatureSettings = \"tnum\""),
        )
    }

    /**
     * The limits screen and the kit component that draws its rows.
     *
     * The bar itself moved into `PhoneDiaryComponents.kt` when the component kit landed, so
     * these assertions read both files: the screen still decides what a row says and hands
     * over the range, and `PdLimitProgressRow` draws the bar and attaches the range.
     */
    private fun limitsSectionSource(): String {
        val screen = File("src/main/java/com/jeffers/phonediary/ui/LimitsSection.kt")
        val component = File("src/main/java/com/jeffers/phonediary/ui/PhoneDiaryComponents.kt")
        return screen.readText() + component.readText()
    }
}
