package com.jeffers.phonediary.ui

import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.moduleResFile
import com.jeffers.phonediary.stringResources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bar a child reads at a glance, the value a screen reader reads in its place, and the
 * badge that says which of the four states the row is in.
 *
 * The ratio is the whole point of this file. A row's sentence says "20 of 30 min left today"
 * while the progress bar and its range semantics expose the complementary consumed progress:
 * 0% at a fresh budget, one third after 10 minutes, and 100% once the limit is spent. Both
 * contracts are checked against the same numbers, including the cases that used to have no
 * good answer: a budget already overspent, and no budget at all.
 *
 * The urgency threshold is checked on both sides of itself, because a boundary is the
 * only place a threshold can be wrong without looking wrong: at exactly a fifth gone, a
 * row says it is running low, and one second earlier it does not.
 *
 * The Compose wiring has no renderer in this repository — there is no Robolectric and no
 * screenshot test — so the last tests read the source, the way `PhoneDiaryThemeTest`
 * and `WindowThemeTest` read the resource files they can reach. They can prove the bar is
 * the Material 3 one, with round caps and the progress attached to the merged row, and that
 * the badge is drawn inside that same merged row rather than beside it; they cannot prove
 * what TalkBack says, which is why the announced value is a pure function and a test of its
 * own.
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
    fun `a fresh budget is empty consumed progress`() {
        assertEquals(1f, listed().remainingFraction, 0f)
        assertEquals(0f, listed().usedFraction, 0f)
    }

    @Test
    fun `a third used leaves two thirds of the remaining-time fact`() {
        val row = listed(used = 600)
        assertEquals(2f / 3f, row.remainingFraction, 0.000001f)
        assertEquals(1f / 3f, row.usedFraction, 0.000001f)
    }

    @Test
    fun `a spent budget is an empty bar`() {
        val spent = listed(used = 1800)
        assertEquals(0f, spent.remainingFraction, 0f)
        assertTrue(spent.isSpent)
    }

    @Test
    fun `overspending cannot draw outside the progress contract`() {
        val spent = listed(used = 9000)
        assertEquals(0f, spent.remainingFraction, 0f)
        assertEquals(1f, spent.usedFraction, 0f)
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
    fun `the announcement uses normalized consumed progress`() {
        val progress = LimitsSummary.progress(listed(used = 600))
        assertEquals(1f / 3f, progress.current, 0.000001f)
        assertEquals(0f..1f, progress.range)
        assertEquals(0, progress.steps)
    }

    @Test
    fun `a spent budget announces full consumed progress`() {
        assertEquals(1f, LimitsSummary.progress(listed(used = 5000)).current, 0f)
    }

    @Test
    fun `a row with no budget gets zero normalized progress`() {
        val progress = LimitsSummary.progress(listed(effectiveBudget = 0))
        assertEquals(0f, progress.current, 0f)
        assertEquals(0f..1f, progress.range)
    }

    @Test
    fun `non finite or non positive ratios are safe`() {
        assertEquals(0f, LimitsSummary.progressFraction(Float.NaN, 1800f), 0f)
        assertEquals(0f, LimitsSummary.progressFraction(Float.POSITIVE_INFINITY, 1800f), 0f)
        assertEquals(0f, LimitsSummary.progressFraction(600f, 0f), 0f)
        assertEquals(1f, LimitsSummary.progressFraction(5000f, 1800f), 0f)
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

    // -----------------------------------------------------------------------
    // The four urgencies
    // -----------------------------------------------------------------------

    @Test
    fun `a budget with most of it left is OK`() {
        assertEquals(LimitUrgency.OK, LimitsSummary.urgency(listed()))
        assertEquals(LimitUrgency.OK, LimitsSummary.urgency(listed(used = 600)))
    }

    @Test
    fun `exactly a fifth left is the line between OK and running low`() {
        // 1800 seconds of budget, 360 left: the threshold is inclusive, so the row says it
        // is running low at the fifth rather than waiting until it is under it. One second
        // earlier is still OK, which is the only side that can be wrong silently.
        assertEquals(LimitUrgency.LOW, LimitsSummary.urgency(listed(used = 1440)))
        assertEquals(LimitUrgency.OK, LimitsSummary.urgency(listed(used = 1439)))
    }

    @Test
    fun `a budget nearly gone is running low, not spent`() {
        assertEquals(LimitUrgency.LOW, LimitsSummary.urgency(listed(used = 1700)))
        assertEquals("2 of 30 min left today", LimitsSummary.sentence(listed(used = 1700)))
    }

    @Test
    fun `a spent budget is spent rather than low`() {
        assertEquals(LimitUrgency.SPENT, LimitsSummary.urgency(listed(used = 1800)))
    }

    @Test
    fun `overspending is spent, never a fifth of a bar`() {
        assertEquals(LimitUrgency.SPENT, LimitsSummary.urgency(listed(used = 5000)))
    }

    @Test
    fun `a rule whose app is gone reads as removed, whatever is left of it`() {
        assertEquals(LimitUrgency.REMOVED, LimitsSummary.urgency(listed(installed = false)))
        // Removed wins over spent: the sentence says the limit no longer applies, and a
        // "used up" badge beside it would be a claim about an app that is not here.
        assertEquals(LimitUrgency.REMOVED, LimitsSummary.urgency(listed(used = 1800, installed = false)))
    }

    @Test
    fun `a row with no budget is spent rather than quietly OK`() {
        assertEquals(LimitUrgency.SPENT, LimitsSummary.urgency(listed(effectiveBudget = 0)))
    }

    @Test
    fun `every urgency owns a tone and a word, and no two share either`() {
        assertEquals(PdBadgeTone.Ok, LimitUrgency.OK.tone)
        assertEquals(PdBadgeTone.Warn, LimitUrgency.LOW.tone)
        assertEquals(PdBadgeTone.Bad, LimitUrgency.SPENT.tone)
        assertEquals("a rule for a gone app is history, not a failure", PdBadgeTone.Neutral, LimitUrgency.REMOVED.tone)
        val words = LimitUrgency.entries.map { it.labelRes }
        assertTrue("no urgency may be wordless", words.none { it == 0 })
        assertEquals("four states, four words", 4, words.toSet().size)
    }

    @Test
    fun `every urgency word is declared in strings xml`() {
        // The words live in strings.xml like the rest of this section's copy; the resource id
        // is carried by the enum, so a missing string would be a badge with no word at all.
        val strings = stringResources()
        val source = mainSource("java/com/jeffers/phonediary/ui/LimitsSummary.kt")
        val used = Regex("R\\.string\\.(\\w+)").findAll(source).map { it.groupValues[1] }.toSet()
        assertTrue("LimitsSummary should name the urgencies' words in strings.xml", used.isNotEmpty())
        used.forEach { name ->
            assertTrue("strings.xml has no <string name=\"$name\">", strings.contains("name=\"$name\""))
        }
    }

    // -----------------------------------------------------------------------
    // The screen and the kit
    // -----------------------------------------------------------------------

    @Test
    fun `the limits section is one card and hands each row its urgency`() {
        val limits = limitsScreenSource()
        assertTrue(
            "the child home is six cards, and this is the one about time",
            limits.contains("PdCard("),
        )
        assertTrue(
            "each row's urgency comes from LimitsSummary, not from the screen's own arithmetic",
            limits.contains("urgency = LimitsSummary.urgency(row)"),
        )
    }

    @Test
    fun `the urgency badge is drawn inside the merged row, so the row is still one swipe`() {
        val row = functionBody(limitsComponentSource(), "fun PdLimitProgressRow(")
        assertTrue(
            "the row should draw the kit's badge rather than a second drawing of a state",
            row.contains("PdStatusBadge("),
        )
        assertTrue(
            "a badge outside the merged container would be a second swipe for the same fact",
            row.indexOf("mergeDescendants = true") < row.indexOf("PdStatusBadge("),
        )
        assertTrue(
            "the badge's word and tone come from the urgency it was handed",
            row.contains("stringResource(urgency.labelRes)") && row.contains("tone = urgency.tone"),
        )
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
            "the merged node carries the normalized range the bar draws",
            source.contains("progressBarRangeInfo = range"),
        )
        assertTrue(
            "the merged node announces the concrete used/limit values with localized minute labels",
            source.contains("contentDescription = description") &&
                source.contains("R.string.limits_progress_description") &&
                source.contains("pluralStringResource(") &&
                source.contains("R.plurals.notification_minutes"),
        )
        val row = functionBody(limitsComponentSource(), "fun PdLimitProgressRow(")
        assertTrue(
            "LinearProgressIndicator must clear its own semantics so TalkBack hears one progress range per row",
            row.substringAfter("LinearProgressIndicator(").substringBefore("color =").contains("clearAndSetSemantics"),
        )
        val englishStrings = moduleResFile("core-ui", "values/strings.xml").readText()
        val spanishStrings = moduleResFile("core-ui", "values-es/strings.xml").readText()
        assertTrue(
            "English limits_progress_description must format localized unit strings",
            englishStrings.contains("<string name=\"limits_progress_description\">%1\$s of %2\$s used</string>"),
        )
        assertTrue(
            "Spanish limits_progress_description must format localized unit strings",
            spanishStrings.contains("<string name=\"limits_progress_description\">%1\$s de %2\$s usados</string>"),
        )
        assertFalse(
            "LimitsSection must not pass raw seconds to limits_progress_description",
            limitsScreenSource().contains("R.string.limits_progress_description,\n                                row.usedSeconds"),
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
     * The limits screen, and the kit component that draws its rows.
     *
     * The bar itself moved into `PhoneDiaryComponents.kt` when the component kit landed, so
     * these assertions read both files: the screen still decides what a row says and hands
     * over the range and the urgency, and `PdLimitProgressRow` draws the bar and the badge
     * and attaches the range. The two are also read apart, because "the section is a card"
     * is a fact about the screen and "the badge rides inside the row" is a fact about the
     * component — asserting either against the concatenation would let a match in the other
     * file stand in for it.
     */
    private fun limitsScreenSource(): String = mainSource("java/com/jeffers/phonediary/guard/LimitsSection.kt")

    private fun limitsComponentSource(): String = mainSource("java/com/jeffers/phonediary/ui/PhoneDiaryComponents.kt")

    private fun limitsSectionSource(): String = limitsScreenSource() + limitsComponentSource()
}
