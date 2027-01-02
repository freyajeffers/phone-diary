package com.jeffers.phonediary.ui

import com.jeffers.phonediary.allMainSources
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.mainSourceFile
import com.jeffers.phonediary.screens.PairedTab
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
// 4. **The limit bar announces the normalized consumed fraction it draws.** The whole row is one
//    node, the range is attached only to an installed app, and the range is
//    `LimitsSummary.progress` — a pure function this test calls, so the announcement cannot
//    drift from the bar. The visible sentence still explains the remaining-time fact.
// 5. **The child home is six cards, in the order a child reads them.** A status header, the
//    limits, the guard that says whether limits can stop anything, the receipt, the name and
//    the copy — each one drawn by the kit, none of them hand-rolled.
// 6. **No screen carries a colour literal.** Only the theme module (`PhoneDiaryPalette.kt`
//    and the `PhoneDiaryTheme.kt` that composes it) may spell `Color(0x…`.
//
// What this cannot prove is how TalkBack sounds on a handset — no Compose test runtime
// exists here. It proves a screen cannot silently lose one of these without a failing test.

class ComposeSemanticsContractTest {
    private fun appSources(): List<File> = allMainSources()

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
        val onboarding = sourceOf("ui/OnboardingAccessibility.kt").replace(Regex("\\s+"), " ")
        assertTrue(
            "minimumTouchTarget() must apply the floor in both dimensions rather than a second number",
            onboarding.contains(
                "fun Modifier.minimumTouchTarget(): Modifier = " +
                    "sizeIn(minWidth = MinimumTouchTarget, minHeight = MinimumTouchTarget)",
            ),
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
        val backup = sourceOf("screens/BackupAccessibility.kt")
        assertTrue(
            "BackupChoiceRow must put the whole row on the floor, not just its checkbox",
            functionBody(backup, "fun BackupChoiceRow(").contains("minimumTouchTarget()"),
        )
    }

    @Test
    fun `the block screen reaches the floor for every control it draws`() {
        val screen = functionBody(sourceOf("guard/BlockScreen.kt"), "fun BlockScreen(")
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
            sourceOf("screens/OnboardingScreen.kt").contains("PdCard(title = "),
        )
    }

    @Test
    fun `the setup and collection screens use the kit for their titles`() {
        val setup = sourceOf("screens/OnboardingScreen.kt")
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
        val components = sourceOf("ui/PhoneDiaryComponents.kt")
        val summaryCard = functionBody(components, "fun PdSummaryCard(")
        assertTrue(
            "PdSummaryCard must clear child semantics so speech is not duplicated",
            summaryCard.contains("clearAndSetSemantics"),
        )
        assertTrue(
            "PdSummaryCard must carry the sentence summarySpeech builds",
            summaryCard.contains("contentDescription = speech"),
        )
        val onboarding = sourceOf("ui/OnboardingAccessibility.kt")
        val block = functionBody(onboarding, "fun SummaryBlock(")
        assertTrue("SummaryBlock must delegate to PdSummaryCard", block.contains("PdSummaryCard("))
        assertFalse(
            "SummaryBlock must not combine mergeDescendants with contentDescription",
            block.contains("mergeDescendants = true"),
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
        assertTrue("the card is one cleared summary focus stop", card.contains("PdSummaryCard("))
        assertTrue(
            "the spoken sentence is built from the card's own three strings",
            card.contains("summarySpeech(title, body, status)"),
        )
    }

    @Test
    fun `a transfer status is a live region whose tone decides its politeness`() {
        val backup = sourceOf("screens/BackupAccessibility.kt")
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
        val askBanner = functionBody(sourceOf("guard/BlockScreen.kt"), "private fun AskStatusBanner(")
        assertTrue(
            "AskStatusBanner must delegate to PdBanner",
            askBanner.contains("PdBanner("),
        )
        assertTrue(
            "the ask's answer must opt into live-region announcements",
            askBanner.contains("announce = true"),
        )
        assertTrue(
            "the banner body carries the formatted prefix and message",
            askBanner.contains("body = announcement"),
        )
        assertFalse(
            "AskStatusBanner must not duplicate child Text in contentDescription",
            askBanner.contains("contentDescription = announcement"),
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
        val limits = sourceOf("guard/LimitsSection.kt")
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
        assertEquals("normalized consumed progress", example.usedFraction, progress.current, 0.0001f)
        assertEquals(0f, progress.range.start, 0f)
        assertEquals(1f, progress.range.endInclusive, 0f)
        assertEquals("a continuous bar announces a percentage", 0, progress.steps)
        assertEquals(
            "the announced value and the drawn fraction are the same ratio",
            example.usedFraction,
            progress.current / progress.range.endInclusive,
            0.0001f,
        )
    }

    @Test
    fun `a spent budget announces full consumed progress`() {
        val spent = LimitRow(packageName = "com.example.app", label = "Example", budgetSeconds = 600, usedSeconds = 900)
        val progress = LimitsSummary.progress(spent)
        assertEquals(1f, progress.current, 0f)
        assertEquals(1f, spent.usedFraction, 0f)
    }

    // -----------------------------------------------------------------------
    // 5. The child home's six cards
    // -----------------------------------------------------------------------

    @Test
    fun `the child home draws every card on exactly one page`() {
        // The home is five pages now, so "the order a child reads them" is two contracts: the
        // order of the pages, and each card drawn once. The cards are named as the page files
        // draw them; a card that moved to two pages would be a duplicate, and one that moved
        // to none is the failure the old single-file test existed to catch.
        val files =
            listOf(
                "PairedHomeTab.kt",
                "PairedDiaryTab.kt",
                "PairedRecordedTab.kt",
                "PairedSettingsTab.kt",
                "PairedAboutTab.kt",
            )
        val cards =
            listOf(
                // Home: what state this phone is in, what is left, whether a limit stops it.
                "PdStatusBanner(",
                "LimitsSection(",
                "GuardSection(",
                "SyncNowSection(",
                "PairedNoticeCards(",
                // Diary: what has been recorded, and the child's copy of it.
                "ChildReceipt(",
                "DiaryCopyCard(",
                // Recorded: what the phone can prove about it.
                "ProofAndPrivacyCard(",
                // Settings: the name, the transfer flow, the sneakernet, management, consent.
                "DeviceNameCard(",
                "BackupSection(",
                "SneakernetSection(",
                "DeviceOwnerStatusScreen(",
                "UserSpaceAdminSection(",
                "ConsentAccessSection(",
                // About: the attribution.
                "LicenceCard(",
            )
        val sources = files.associateWith { file -> sourceOf("screens/$file") }
        cards.forEach { card ->
            val holders = sources.filterValues { source -> source.contains(card) }.keys
            assertEquals("$card must be drawn on exactly one page", 1, holders.size)
        }

        // And the pages are reachable in one order, with Diary among them.
        val strip = functionBody(sourceOf("screens/PairedScreen.kt"), "fun PairedScreen(")
        val order =
            listOf(
                "PairedTab.Home ->",
                "PairedTab.Diary ->",
                "PairedTab.Recorded ->",
                "PairedTab.Settings ->",
                "PairedTab.About ->",
            )
        val positions = order.map { page -> strip.indexOf(page) }
        assertTrue(
            "the paired screen does not draw ${order.filterIndexed { index, _ -> positions[index] < 0 }}",
            positions.none { it < 0 },
        )
        assertEquals("the pages are drawn in the order the strip lists them", positions.sorted(), positions)
    }

    @Test
    fun `every card on the child home is the kit's card`() {
        val main = sourceOf("screens/PairedScreen.kt")
        listOf(
            "screens/ChildReceipt.kt" to "fun ChildReceipt(",
            "screens/DeviceNameCard.kt" to "fun DeviceNameCard(",
            "screens/DiaryCopyCard.kt" to "fun DiaryCopyCard(",
        ).forEach { (file, signature) ->
            val what = signature.removePrefix("fun ").removeSuffix("(")
            assertTrue(
                "$what is a card with its own heading rather than a heading in a column",
                functionBody(sourceOf(file), signature).contains("PdCard(title = "),
            )
        }
        assertTrue(
            "the limits are one card of the six",
            sourceOf("guard/LimitsSection.kt").contains("PdCard("),
        )
        assertTrue(
            "the status header is the kit's banner",
            functionBody(sourceOf("screens/PairedHomeTab.kt"), "fun PairedHomeTab(").contains("PdStatusBanner("),
        )
        // The host itself draws no card: it is the strip and one page at a time.
        val host = functionBody(main, "fun PairedScreen(")
        assertFalse("the tab host draws a card of its own", host.contains("PdCard("))
        assertTrue("the host draws the strip", host.contains("PairedTabStrip("))
    }

    @Test
    fun `the tab strip is a selectable group of tabs that wraps and keeps the floor`() {
        val strip = functionBody(sourceOf("screens/PairedTabs.kt"), "fun PairedTabStrip(")
        assertTrue("TalkBack has to hear a tab list, not five texts", strip.contains("selectableGroup()"))
        assertTrue("a tab is selectable with the Tab role", strip.contains("role = Role.Tab"))
        assertTrue("and says whether it is the selected one", strip.contains("selected = isSelected"))
        assertTrue("a finger presses a tab, so it carries the 48dp floor", strip.contains("minimumTouchTarget()"))
        assertTrue("each icon tab announces its destination label to TalkBack", strip.contains("contentDescription = tab.label"))
        assertFalse("no fixed-width row of tabs", strip.contains("TabRow("))
        assertTrue(
            "selected state uses a pill indicator container as well as tint",
            strip.contains("RoundedCornerShape(16.dp)") && strip.contains("secondaryContainer"),
        )
        assertEquals(
            "the tab set is the five pages, and Diary is one of them",
            listOf("Home", "Diary", "Recorded", "Settings", "About"),
            PairedTab.entries.map { it.label },
        )
    }

    @Test
    fun `the guard banner interrupts when a limit cannot stop anything`() {
        val guard = functionBody(sourceOf("PermissionCards.kt"), "fun GuardSection(")
        assertTrue("the guard is the kit's banner, not a red box drawn by hand", guard.contains("PdStatusBanner("))
        assertTrue("a phone that cannot block anything is the failure tone", guard.contains("PdBadgeTone.Bad"))
        assertTrue(
            "the guard that just went off interrupts the reader instead of waiting its turn",
            guard.contains("announce = true"),
        )
        assertTrue(
            "the banner carries the one action that fixes it",
            guard.contains("action = {") && guard.contains("PdPrimaryButton("),
        )
        val statusBanner = functionBody(sourceOf("ui/PhoneDiaryComponents.kt"), "fun PdStatusBanner(")
        assertTrue(
            "PdStatusBanner must delegate to PdBanner",
            statusBanner.contains("PdBanner("),
        )
        val banner = functionBody(sourceOf("ui/PhoneDiaryComponents.kt"), "fun PdBanner(")
        assertTrue(
            "politeness follows the tone, as it does for a callout",
            banner.contains("if (announce) liveRegion = pdLiveRegion(tone)"),
        )
        assertTrue(
            "the action is drawn inside the banner rather than beside it",
            banner.contains("if (action != null)"),
        )
        assertTrue(
            "leading decorative visuals are cleared from semantics",
            banner.contains("clearAndSetSemantics"),
        )
    }

    // -----------------------------------------------------------------------
    // 5b. Repo-wide semantic-safety guardrails
    // -----------------------------------------------------------------------

    @Test
    fun `no merged container attaches a redundant contentDescription`() {
        // Only two non-duplicating containers are permitted:
        // - CalmSkeleton: every child Box is cleared via clearAndSetSemantics {}, no child Text.
        // - PdLimitProgressRow: supplies complementary used/budget minutes alongside remaining-time Text.
        val allowed =
            setOf(
                "CalmSkeleton.kt:CalmSkeleton",
                "PhoneDiaryComponents.kt:PdLimitProgressRow",
            )
        val offenders =
            appSources().flatMap { file ->
                mergedContentDescriptionViolations(file.name, codeOnly(file.readText()))
                    .filterNot { it in allowed }
            }
        assertTrue(
            "mergeDescendants = true must not be combined with contentDescription (use clearAndSetSemantics " +
                "or let child Text provide the label); found $offenders",
            offenders.isEmpty(),
        )
    }

    @Test
    fun `no merged container wraps SectionHeading`() {
        val offenders =
            appSources().flatMap { file ->
                mergedSectionHeadingViolations(file.name, codeOnly(file.readText()))
            }
        assertTrue(
            "SectionHeading must remain an unmerged heading node, never inside mergeDescendants = true; " +
                "found $offenders",
            offenders.isEmpty(),
        )
    }

    @Test
    fun `the repo-wide semantics guards catch regressions`() {
        val duplicateSnippet =
            """
            fun BadSummary(text: String) {
                Column(modifier = Modifier.semantics(mergeDescendants = true) { contentDescription = text }) {
                    Text(text)
                }
            }
            """.trimIndent()
        assertEquals(
            listOf("Bad.kt:BadSummary"),
            mergedContentDescriptionViolations("Bad.kt", duplicateSnippet),
        )

        val mergedHeadingSnippet =
            """
            fun BadBanner(title: String, body: String) {
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .semantics(mergeDescendants = true) {
                                liveRegion = LiveRegionMode.Polite
                            },
                ) {
                    Column {
                        SectionHeading(text = title)
                        Text(text = body)
                    }
                }
            }
            """.trimIndent()
        assertEquals(
            listOf("Bad.kt:BadBanner"),
            mergedSectionHeadingViolations("Bad.kt", mergedHeadingSnippet),
        )
    }

    private fun mergedContentDescriptionViolations(
        fileName: String,
        code: String,
    ): List<String> {
        val violations = mutableListOf<String>()
        val pattern = Regex("""semantics\s*\(\s*mergeDescendants\s*=\s*true\s*\)\s*\{""")
        for (match in pattern.findAll(code)) {
            val braceStart = code.indexOf('{', match.range.first)
            val lambdaBody = extractBraceBlock(code, braceStart) ?: continue
            if (Regex("""\bcontentDescription\s*=""").containsMatchIn(lambdaBody)) {
                val fnName = enclosingFunctionName(code, match.range.first)
                violations.add("$fileName:$fnName")
            }
        }
        return violations
    }

    private fun mergedSectionHeadingViolations(
        fileName: String,
        code: String,
    ): List<String> {
        val violations = mutableListOf<String>()
        val pattern = Regex("""semantics\s*\(\s*mergeDescendants\s*=\s*true\s*\)""")
        for (match in pattern.findAll(code)) {
            val contentLambda = enclosingTrailingLambda(code, match.range.last + 1) ?: continue
            if (contentLambda.contains("SectionHeading(")) {
                val fnName = enclosingFunctionName(code, match.range.first)
                violations.add("$fileName:$fnName")
            }
        }
        return violations
    }

    private fun enclosingTrailingLambda(
        code: String,
        afterSemanticsParen: Int,
    ): String? {
        var cursor = skipWhitespace(code, afterSemanticsParen)
        if (cursor < code.length && code[cursor] == '{') {
            cursor = endOfBraceBlock(code, cursor) ?: return null
        }
        var parenDepth = 1
        var inString = false
        var escaped = false
        while (cursor < code.length && parenDepth > 0) {
            val ch = code[cursor]
            when {
                inString -> {
                    when {
                        escaped -> escaped = false
                        ch == '\\' -> escaped = true
                        ch == '"' -> inString = false
                    }
                    cursor++
                }
                ch == '"' -> {
                    inString = true
                    cursor++
                }
                ch == '(' -> {
                    parenDepth++
                    cursor++
                }
                ch == ')' -> {
                    parenDepth--
                    cursor++
                }
                ch == '{' -> {
                    cursor = endOfBraceBlock(code, cursor) ?: return null
                }
                ch == '}' -> return null
                else -> cursor++
            }
        }
        if (parenDepth != 0) return null
        val lambdaStart = skipWhitespace(code, cursor)
        if (lambdaStart >= code.length || code[lambdaStart] != '{') return null
        return extractBraceBlock(code, lambdaStart)
    }

    private fun skipWhitespace(
        code: String,
        start: Int,
    ): Int {
        var cursor = start
        while (cursor < code.length && code[cursor].isWhitespace()) cursor++
        return cursor
    }

    private fun extractBraceBlock(
        code: String,
        braceStart: Int,
    ): String? {
        val end = endOfBraceBlock(code, braceStart) ?: return null
        return code.substring(braceStart, end)
    }

    private fun endOfBraceBlock(
        code: String,
        braceStart: Int,
    ): Int? {
        if (braceStart !in code.indices || code[braceStart] != '{') return null
        var depth = 0
        var inString = false
        var escaped = false
        var index = braceStart
        while (index < code.length) {
            val ch = code[index]
            when {
                inString ->
                    when {
                        escaped -> escaped = false
                        ch == '\\' -> escaped = true
                        ch == '"' -> inString = false
                    }
                ch == '"' -> inString = true
                ch == '{' -> depth++
                ch == '}' -> {
                    depth--
                    if (depth == 0) return index + 1
                }
            }
            index++
        }
        return null
    }

    private fun enclosingFunctionName(
        code: String,
        offset: Int,
    ): String =
        Regex("""\bfun\s+(?:[A-Za-z0-9_<>.,\s]+\.)?([A-Za-z0-9_]+)\s*\(""")
            .findAll(code.substring(0, offset))
            .lastOrNull()
            ?.groupValues
            ?.get(1)
            ?: "<top-level>"

    @Test
    fun `the receipt collapses and says which way it is`() {
        val receipt = functionBody(sourceOf("screens/ChildReceipt.kt"), "fun ChildReceipt(")
        assertTrue("one control, and it is a kit control", receipt.contains("PdSecondaryButton("))
        assertTrue(
            "a screen reader hears the state rather than having to try the control",
            receipt.contains("stateDescription = if (expanded) \"Expanded\" else \"Collapsed\""),
        )
        assertTrue("TalkBack can expand it from the actions menu", receipt.contains("expand {"))
        assertTrue("and collapse it the same way", receipt.contains("collapse {"))
    }

    // -----------------------------------------------------------------------
    // 6. Colours
    // -----------------------------------------------------------------------

    @Test
    fun `no screen carries a colour literal`() {
        val themeFiles = setOf("PhoneDiaryPalette.kt", "PhoneDiaryTheme.kt")
        themeFiles.forEach { name ->
            assertTrue(
                "the theme module owns the palette, so $name must exist",
                mainSourceFile("java/com/jeffers/phonediary/ui/$name").isFile,
            )
        }
        val offenders =
            appSources()
                .filter { file -> file.name !in themeFiles && codeOnly(file.readText()).contains("Color(0x") }
                .map { file -> file.path }
        assertTrue("colour literals belong in $themeFiles; also found in $offenders", offenders.isEmpty())
    }
}
