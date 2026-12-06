package com.jeffers.phonediary.ui

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// The Android half of the Stage 1A exit gate.
//
// This repository has no Robolectric and no Compose test runtime, so a screen's semantics
// are checked where they are written: the composable's own source. That is the idiom
// `OnboardingAccessibilityTest`, `BackupAccessibilityTest` and `WindowThemeTest` already
// use; what this suite adds is a single place that holds the *vocabulary* together, so a
// later screen cannot re-implement a heading, a merged status card, a progress announcement
// or the 48dp floor differently and still pass.
//
// Five contracts:
//
// 1. **The floor is 48dp and it is declared once.** `MinimumTouchTarget` has one home in
//    `ui/OnboardingAccessibility.kt`, `minimumTouchTarget()` applies it to a control, and
//    the kit's own controls — plus the block screen, which predates the kit and cannot
//    depend on it — carry it.
// 2. **A title is a heading, not just larger type.** `heading()` is declared exactly once,
//    inside `SectionHeading`; `PdCard` renders its title through it; the setup and
//    collection screens reach for the kit instead of drawing their own titles.
// 3. **A status is one spoken fact.** `SummaryBlock` merges its children and carries the
//    sentence `summarySpeech` builds; the bullet and the transfer spinner are cleared from
//    the tree; a transfer's status is a live region whose politeness comes from its tone.
// 4. **The limit bar announces the number it draws.** The whole row is one node, the range
//    is attached only to an installed app, and the range is `LimitsSummary.progress` — a
//    pure function this test calls, so the announcement cannot drift from the bar.
// 5. **No screen carries a colour literal.** Only the theme module (`PhoneDiaryPalette.kt`
//    and the `PhoneDiaryTheme.kt` that composes it) may spell `Color(0x…`.
//
// What this cannot prove is how TalkBack sounds on a handset — no Compose test runtime
// exists here. It proves a screen cannot silently lose one of these without a failing test.

class ComposeSemanticsContractTest {
    private fun appSources(): List<File> =
        File("src/main/java")
            .walkTopDown()
            .filter { file -> file.isFile && file.extension == "kt" }
            .toList()

    private fun sourceOf(relativePath: String): String = codeOnly(mainSource("java/com/jeffers/phonediary/$relativePath"))

    // -----------------------------------------------------------------------
    // 1. The 48dp floor
    // -----------------------------------------------------------------------

    @Test
    fun `the touch floor is forty-eight dp with one declaration`() {
        assertEquals(48f, MinimumTouchTarget.value, 0f)
        val declarations =
            appSources().filter { file ->
                Regex("""\bval MinimumTouchTarget\b""").containsMatchIn(codeOnly(file.readText()))
            }
        assertEquals(
            "MinimumTouchTarget must be declared once, in the shared kit; also found in $declarations",
            1,
            declarations.size,
        )
        val onboarding = sourceOf("ui/OnboardingAccessibility.kt")
        assertTrue(
            "minimumTouchTarget() must apply the floor rather than a second number",
            onboarding.contains("fun Modifier.minimumTouchTarget(): Modifier = heightIn(min = MinimumTouchTarget)"),
        )
    }

    @Test
    fun `the kit's own controls carry the floor`() {
        val components = sourceOf("ui/PhoneDiaryComponents.kt")
        listOf(
            "fun PdPrimaryButton(",
            "fun PdSecondaryButton(",
            "fun PdDangerButton(",
            "fun PdReasonChipGroup(",
        ).forEach { component ->
            assertTrue(
                "$component must apply minimumTouchTarget()",
                functionBody(components, component).contains("minimumTouchTarget()"),
            )
        }
        // The v0.5 names are delegations now, so the floor they promise is the kit's.
        val onboarding = sourceOf("ui/OnboardingAccessibility.kt")
        assertTrue(
            "PrimaryAction must delegate to the kit's button rather than drawing a second one",
            functionBody(onboarding, "fun PrimaryAction(").contains("PdPrimaryButton("),
        )
        assertTrue(
            "TextAction is still the quiet text button, so it carries its own floor",
            functionBody(onboarding, "fun TextAction(").contains("minimumTouchTarget()"),
        )
        val backup = sourceOf("ui/BackupAccessibility.kt")
        assertTrue(
            "BackupChoiceRow must put the whole row on the floor, not just its checkbox",
            functionBody(backup, "fun BackupChoiceRow(").contains("minimumTouchTarget()"),
        )
    }

    @Test
    fun `the block screen reaches the floor for every control it draws`() {
        val screen = functionBody(sourceOf("guard/BlockScreen.kt"), "internal fun BlockScreen(")
        // Five reason chips, the ask button, and Close: the screen draws none of them any
        // more, and each of the kit's controls carries the floor itself.
        listOf("PdReasonChipGroup(", "PdPrimaryButton(", "PdSecondaryButton(").forEach { control ->
            assertTrue("BlockScreen must draw its controls through $control", screen.contains(control))
        }
        val components = sourceOf("ui/PhoneDiaryComponents.kt")
        assertTrue(
            "the kit applies the floor once per control rather than per screen",
            Regex("""minimumTouchTarget\(\)""").findAll(components).count() >= 4,
        )
    }

    // -----------------------------------------------------------------------
    // 2. Headings
    // -----------------------------------------------------------------------

    @Test
    fun `heading semantics have one owner, and it is the shared kit`() {
        val owners =
            appSources().filter { file -> Regex("""\bheading\(\)""").containsMatchIn(codeOnly(file.readText())) }
        assertEquals("heading() belongs in SectionHeading only; also found in $owners", 1, owners.size)
        assertEquals("OnboardingAccessibility.kt", owners.single().name)
        val heading = functionBody(sourceOf("ui/OnboardingAccessibility.kt"), "fun SectionHeading(")
        assertTrue(
            "SectionHeading must attach heading() semantics",
            Regex("""semantics\s*\{\s*heading\(\)\s*}""").containsMatchIn(heading),
        )
    }

    @Test
    fun `a card title goes through the heading, not around it`() {
        val components = sourceOf("ui/PhoneDiaryComponents.kt")
        assertTrue(
            "PdCard must render its title as a SectionHeading",
            functionBody(components, "fun PdCard(").contains("SectionHeading(text = title)"),
        )
        // One card, one name: the setup screen was the compatibility name's last caller, so
        // it draws the kit's card directly and the alias went with it.
        val onboarding = sourceOf("ui/OnboardingAccessibility.kt")
        assertFalse(
            "WarmPaperCard has no callers left; a second name for one card is a second place to look",
            onboarding.contains("fun WarmPaperCard("),
        )
        assertTrue(
            "the setup screen's cards are the kit's card",
            sourceOf("MainActivity.kt").contains("PdCard(title = "),
        )
    }

    @Test
    fun `the setup and collection screens use the kit for their titles`() {
        val setup = sourceOf("MainActivity.kt")
        assertTrue("the setup screen should draw the kit's cards", setup.contains("PdCard("))
        assertTrue("the setup screen should use SectionHeading", setup.contains("SectionHeading("))
        val consent = sourceOf("ConsentAccessSection.kt")
        assertTrue("collection rows should be consent cards", consent.contains("PdConsentCard("))
        assertTrue("collection rows should be titled sections", consent.contains("SectionHeading("))
    }

    // -----------------------------------------------------------------------
    // 3. Spoken statuses
    // -----------------------------------------------------------------------

    @Test
    fun `a summary block is one focus stop with one sentence`() {
        val onboarding = sourceOf("ui/OnboardingAccessibility.kt")
        val block = functionBody(onboarding, "fun SummaryBlock(")
        assertTrue("SummaryBlock must merge its descendants", block.contains("mergeDescendants = true"))
        assertTrue(
            "SummaryBlock must carry the sentence summarySpeech builds",
            block.contains("contentDescription = speech"),
        )
        // The bullet is decoration: five of them in a row must not be five focus stops.
        assertTrue(
            "BulletLine must clear the bullet from the semantics tree",
            functionBody(onboarding, "fun BulletLine(").contains("clearAndSetSemantics"),
        )
    }

    @Test
    fun `the collection rows speak their name, description and state as one sentence`() {
        val consent = sourceOf("ConsentAccessSection.kt")
        assertTrue(
            "the row hands the card the three strings it draws",
            consent.contains("status = statusText(row)") && consent.contains("title = row.label"),
        )
        val card = functionBody(sourceOf("ui/PhoneDiaryComponents.kt"), "fun PdConsentCard(")
        assertTrue("the card is one merged focus stop", card.contains("SummaryBlock("))
        assertTrue(
            "the spoken sentence is built from the card's own three strings",
            card.contains("summarySpeech(title, body, status)"),
        )
    }

    @Test
    fun `a transfer status is a live region whose tone decides its politeness`() {
        val backup = sourceOf("ui/BackupAccessibility.kt")
        val line = functionBody(backup, "fun BackupNoticeLine(")
        assertTrue(
            "BackupNoticeLine must take its live-region mode from the notice's tone",
            line.contains("liveRegion = liveRegionFor(notice.tone)"),
        )
        assertTrue(
            "the spinner is decoration beside a sentence that says the same thing",
            line.contains("clearAndSetSemantics"),
        )
    }

    @Test
    fun `the block screen announces the answer to an ask`() {
        val screen = functionBody(sourceOf("guard/BlockScreen.kt"), "private fun AskStatusBanner(")
        assertTrue(
            "the ask's answer must be a live region, or it arrives silently",
            screen.contains("liveRegion = pdLiveRegion(tone)"),
        )
        assertTrue(
            "the band is one spoken sentence, prefix included",
            screen.contains("contentDescription = announcement"),
        )
        assertTrue(
            "a failure is the state that interrupts the reader",
            functionBody(sourceOf("guard/BlockScreen.kt"), "private fun toneFor(")
                .contains("is AskStatus.OfflineError -> PdBadgeTone.Bad"),
        )
    }

    // -----------------------------------------------------------------------
    // 4. The progress announcement
    // -----------------------------------------------------------------------

    @Test
    fun `the limit row is one node and its announced range is the drawn range`() {
        val limits = sourceOf("ui/LimitsSection.kt")
        val row = functionBody(sourceOf("ui/PhoneDiaryComponents.kt"), "fun PdLimitProgressRow(")
        assertTrue("the row must merge its descendants", row.contains("mergeDescendants = true"))
        assertTrue(
            "the screen hands the row the range LimitsSummary computed",
            limits.contains("announced = if (row.isInstalled) LimitsSummary.progress(row) else null"),
        )
        assertTrue(
            "the row attaches the range it was handed, so it cannot drift from the sentence",
            row.contains("progressBarRangeInfo = range"),
        )
        assertTrue(
            "an uninstalled app keeps its sentence and loses its bar, so it must lose the range too",
            row.contains("if (announced != null)"),
        )

        val example = LimitRow(packageName = "com.example.app", label = "Example", budgetSeconds = 1800, usedSeconds = 600)
        val progress = LimitsSummary.progress(example)
        assertEquals("what is left, not what is used", 1200f, progress.current, 0f)
        assertEquals(0f, progress.range.start, 0f)
        assertEquals(1800f, progress.range.endInclusive, 0f)
        assertEquals("a continuous bar announces a percentage", 0, progress.steps)
        assertEquals(
            "the announced value and the drawn fraction are the same ratio",
            example.remainingFraction,
            progress.current / progress.range.endInclusive,
            0.0001f,
        )
    }

    @Test
    fun `a spent budget announces zero and never a negative`() {
        val spent = LimitRow(packageName = "com.example.app", label = "Example", budgetSeconds = 600, usedSeconds = 900)
        val progress = LimitsSummary.progress(spent)
        assertEquals(0f, progress.current, 0f)
        assertEquals(0f, spent.remainingFraction, 0f)
    }

    // -----------------------------------------------------------------------
    // 5. Colours
    // -----------------------------------------------------------------------

    @Test
    fun `no screen carries a colour literal`() {
        val themeFiles = setOf("PhoneDiaryPalette.kt", "PhoneDiaryTheme.kt")
        themeFiles.forEach { name ->
            assertTrue(
                "the theme module owns the palette, so $name must exist",
                File("src/main/java/com/jeffers/phonediary/ui/$name").isFile,
            )
        }
        val offenders =
            appSources()
                .filter { file -> file.name !in themeFiles && codeOnly(file.readText()).contains("Color(0x") }
                .map { file -> file.path }
        assertTrue("colour literals belong in $themeFiles; also found in $offenders", offenders.isEmpty())
    }
}
