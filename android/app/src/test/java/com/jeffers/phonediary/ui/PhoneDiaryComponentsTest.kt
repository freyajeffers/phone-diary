package com.jeffers.phonediary.ui

import androidx.compose.ui.semantics.LiveRegionMode
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The component kit's contract, in the two forms this repository can check.
 *
 * The kit is held to its promises in the same way the screens are: the arithmetic as plain
 * functions (`pdMotionDuration`, `pdMotionLevel`), and the drawing by reading the source it
 * is written in. W02-34 added a visual matrix that does render these components, but a
 * screenshot answers "does it look right" — not "is the floor 48dp" or "does the check
 * follow the platform" — so the source-level contracts stay as they are. That is weaker than a render, and the file says so; what it can prove is
 * that a later edit cannot quietly drop the floor, spell a colour, hard-code a measurement,
 * stop following the platform's animation setting, or leave a screen drawing its own copy
 * of a card.
 *
 * The kit's own budget is part of the contract: Detekt allows eleven functions per file
 * (`allowedFunctionsPerFile: 11`, private functions included), so the nine components plus
 * their one drawing helper are counted here rather than discovered in CI.
 */
class PhoneDiaryComponentsTest {
    private val kit = mainSource("java/com/jeffers/phonediary/ui/PhoneDiaryComponents.kt")
    private val code = codeOnly(kit)
    private val tokens = mainSource("java/com/jeffers/phonediary/ui/PdComponentMetrics.kt")
    private val motion = codeOnly(mainSource("java/com/jeffers/phonediary/ui/MotionTokens.kt"))

    private fun body(signature: String): String = functionBody(code, signature)

    private fun screen(path: String): String = codeOnly(mainSource("java/com/jeffers/phonediary/$path"))

    // -----------------------------------------------------------------------
    // 1. The kit exists, in one file, inside its function budget
    // -----------------------------------------------------------------------

    @Test
    fun `the plan's nine components live in one file`() {
        listOf(
            "fun PdCard(",
            "fun PdCalloutBox(",
            "fun PdConsentCard(",
            "fun PdPrimaryButton(",
            "fun PdSecondaryButton(",
            "fun PdDangerButton(",
            "fun PdLimitProgressRow(",
            "fun PdReasonChipGroup(",
            "fun PdStatusBanner(",
        ).forEach { component ->
            assertTrue("PhoneDiaryComponents.kt must declare $component", code.contains(component))
        }
    }

    @Test
    fun `the file stays inside detekt's eleven-function budget`() {
        val functions =
            code
                .lines()
                .count { line ->
                    Regex("""^(?:fun |internal fun |private fun )""").containsMatchIn(line.trim())
                }
        // Nine public components and one drawing helper: the kit is deliberately not the
        // place a screen's own private helpers live, because the budget is per file.
        assertTrue("the kit declares $functions functions; detekt allows 11", functions <= 11)
        assertEquals("nine components and one drawing helper", 10, functions)
    }

    // -----------------------------------------------------------------------
    // 2. No colour literal and no raw measurement
    // -----------------------------------------------------------------------

    @Test
    fun `no component spells a colour`() {
        assertFalse(
            "every colour in the kit is a Material role or an extended role",
            Regex("""\bColor\(""").containsMatchIn(code),
        )
        listOf("Color.White", "Color.Black", "Color.Gray", "Color.Red", "Color.Green", "Color.Blue")
            .forEach { literal ->
                assertFalse("$literal is a colour literal", code.contains(literal))
            }
        assertTrue(
            "the extended roles are read through the composition local, like every other role",
            code.contains("LocalPhoneDiaryExtendedColors") || code.contains("pdBadgeColors("),
        )
    }

    @Test
    fun `every measurement is a token rather than a literal`() {
        // `0.dp` is the absence of a size rather than a chosen one: the bar's gap is zero
        // because a budget bar has no gap, not because zero won an argument.
        val literals =
            Regex("""\b\d+(?:\.\d+)?\.dp\b""")
                .findAll(code)
                .map { it.value }
                .filter { it != "0.dp" }
                .toList()
        assertTrue(
            "lengths come from PdComponentMetrics, PhoneDiarySpacing or PhoneDiaryRadii; found $literals",
            literals.isEmpty(),
        )
        assertTrue("the kit's numbers have one home", tokens.contains("object PdComponentMetrics"))
        assertTrue("a consent card is 56dp", tokens.contains("val ConsentCardHeight: Dp = 56.dp"))
        assertTrue("a limit bar is 8dp", tokens.contains("val BarHeight: Dp = 8.dp"))
        assertTrue("the plan's two numbers are the tokens the kit uses", code.contains("PdComponentMetrics."))
    }

    // -----------------------------------------------------------------------
    // 3. The floor belongs to the control
    // -----------------------------------------------------------------------

    @Test
    fun `every component a finger presses carries the floor`() {
        listOf("fun PdPrimaryButton(", "fun PdSecondaryButton(", "fun PdDangerButton(").forEach { button ->
            assertTrue(
                "$button must apply minimumTouchTarget()",
                body(button).contains("minimumTouchTarget()"),
            )
        }
        assertTrue(
            "each reason chip is lifted from Material's 32dp to the floor",
            body("fun PdReasonChipGroup(").contains("minimumTouchTarget()"),
        )
        assertTrue(
            "a consent card's only control is the shared primary button",
            body("fun PdConsentCard(").contains("PdPrimaryButton("),
        )
    }

    // -----------------------------------------------------------------------
    // 4. The consent check: drawn, announced once, and slower only if asked
    // -----------------------------------------------------------------------

    @Test
    fun `the consent card is a 56dp card with one spoken sentence`() {
        val card = body("fun PdConsentCard(")
        assertEquals("a consent card is 56dp", 56f, PdComponentMetrics.ConsentCardHeight.value, 0f)
        assertTrue("the card keeps the floor it was given", card.contains("heightIn(min = PdComponentMetrics.ConsentCardHeight)"))
        assertTrue(
            "the name, the description and the state are one sentence built from the same strings",
            card.contains("summarySpeech(title, body, status)"),
        )
        assertTrue(
            "the tick is the sentence drawn, so it must not be a second focus stop",
            card.contains("clearAndSetSemantics"),
        )
        assertFalse(
            "a consent card never offers a way to take a grant back",
            card.contains("Turn off") || card.contains("setCategoryOptedIn(false"),
        )
    }

    @Test
    fun `the check is drawn and its length follows the platform's animation speed`() {
        assertEquals(
            "two drawings: the consent check and the banner's silhouette",
            2,
            Regex("""\bCanvas\(""").findAll(code).count(),
        )
        val card = body("fun PdConsentCard(")
        assertTrue(
            "the drawing is the kit's own, not an asset",
            card.contains("drawPdCheckmark(") && code.contains("private fun DrawScope.drawPdCheckmark("),
        )
        assertTrue(
            "the duration is the platform's scale times the plan's fast token",
            card.contains("pdMotionDuration(MotionTokens.FAST, durationScale)"),
        )
        assertTrue(
            "the scale arrives from the window's provider rather than a read per card",
            card.contains("LocalMotionScale.current"),
        )
        assertTrue(
            "the scale is read from the platform, not assumed",
            motion.contains("Settings.Global.ANIMATOR_DURATION_SCALE"),
        )
        assertTrue(
            "one provider resolves the setting for the whole window",
            motion.contains("fun PdMotionProvider(") &&
                motion.contains("LocalMotionScale provides scale") &&
                motion.contains("LocalReducedMotion provides reducedMotion(scale)"),
        )
    }

    @Test
    fun `an animation scale of zero draws the check without animating`() {
        assertEquals(0, pdMotionDuration(MotionTokens.FAST, 0f))
        assertEquals("a negative scale is not something Android writes; treat it as off", 0, pdMotionDuration(180, -1f))
        assertEquals("a zero-length base is not an animation", 0, pdMotionDuration(0, 1f))
    }

    @Test
    fun `the check takes the platform's speed rather than its own`() {
        assertEquals(MotionTokens.BASE, pdMotionDuration(MotionTokens.BASE, 1f))
        // The setting is a *duration* scale, not a speed: 2x means an animation takes twice
        // as long, so the base 200ms becomes 400ms. Reading it as a speed would animate for
        // half as long as the person asked.
        assertEquals("a doubled duration scale doubles the duration", 400, pdMotionDuration(MotionTokens.BASE, 2f))
        assertEquals("a halved duration scale halves the duration", 100, pdMotionDuration(MotionTokens.BASE, 0.5f))
        assertEquals("a fractional scale rounds to the nearest millisecond", 300, pdMotionDuration(MotionTokens.BASE, 1.5f))
    }

    // -----------------------------------------------------------------------
    // 5. The rest of the kit's promises
    // -----------------------------------------------------------------------

    @Test
    fun `the primary button says it is working and then stops accepting presses`() {
        val primary = body("fun PdPrimaryButton(")
        assertTrue("the spinner is inline", primary.contains("CircularProgressIndicator("))
        assertTrue(
            "a second press while the first is in flight is refused",
            primary.contains("enabled = enabled && !loading"),
        )
        assertTrue(
            "the spinner spins in the button's own content colour, or it is invisible",
            primary.contains("LocalContentColor.current"),
        )
        assertTrue(
            "the spinner is decoration beside the sentence",
            primary.contains("clearAndSetSemantics"),
        )
    }

    @Test
    fun `the danger button is drawn in the failure container, never the accent`() {
        val danger = body("fun PdDangerButton(")
        assertTrue(danger.contains("MaterialTheme.colorScheme.errorContainer"))
        assertTrue(danger.contains("MaterialTheme.colorScheme.onErrorContainer"))
        assertFalse("a destructive confirm must not be the accent", danger.contains("colorScheme.primary"))
    }

    @Test
    fun `the limit row is one node and announces the range it was handed`() {
        val row = body("fun PdLimitProgressRow(")
        assertTrue("the row merges its descendants", row.contains("mergeDescendants = true"))
        assertTrue(
            "the announced range is the caller's, so it cannot drift from the sentence",
            row.contains("progressBarRangeInfo = range"),
        )
        assertTrue("the bar is the Material 3 one", row.contains("LinearProgressIndicator("))
        assertTrue("the bar is 8dp thick", row.contains("height(PdComponentMetrics.BarHeight)"))
        assertTrue("the caps are round", row.contains("StrokeCap.Round"))
        assertTrue(
            "the progress track carries a 1dp outline pill border",
            row.contains(".border(") &&
                row.contains("PhoneDiarySpacing.Hairline") &&
                row.contains("MaterialTheme.colorScheme.outline") &&
                row.contains("RoundedCornerShape(PhoneDiaryRadii.Pill)"),
        )
        assertTrue(
            "the numbers are tabular so a countdown does not move the sentence",
            row.contains("fontFeatureSettings = \"tnum\""),
        )
        assertTrue(
            "an uninstalled app keeps its sentence and loses its bar",
            row.contains("if (announced != null)"),
        )
    }

    @Test
    fun `every reason preset renders as a FilterChip in the wrapping FlowRow`() {
        val chips = body("fun PdReasonChipGroup(")
        assertTrue("the chips wrap at 200% font scale", chips.contains("FlowRow("))
        assertTrue("every supplied reason is materialized", chips.contains("reasons.forEach { reason ->"))
        assertTrue("they are chips, not buttons", chips.contains("FilterChip("))
        assertTrue("the selection is the caller's", chips.contains("selected = isSelected"))
        assertTrue("the words live in strings.xml", chips.contains("Text(stringResource(reason))"))
        assertTrue(
            "tapping the chosen chip again clears it",
            chips.contains("onSelect(if (isSelected) null else reason)"),
        )
        assertTrue("reason chips use the shared high-contrast colors", chips.contains("colors = pdFilterChipColors()"))
        assertTrue(
            "reason chips use the shared outline border",
            chips.contains("border = pdFilterChipBorder(enabled = enabled, selected = isSelected)"),
        )
    }

    @Test
    fun `shared filter chip helpers enforce outline borders and primary selection across call sites`() {
        val chipDefaults = codeOnly(mainSource("java/com/jeffers/phonediary/ui/PhoneDiaryChipDefaults.kt"))
        val chipColors = chipDefaults.substringAfter("fun pdFilterChipColors(").substringBefore("fun pdFilterChipBorder(")
        val chipBorder = chipDefaults.substringAfter("fun pdFilterChipBorder(")

        assertFalse("chip defaults must not spell colour literals", Regex("""\bColor\(""").containsMatchIn(chipDefaults))
        assertTrue(
            "selected chip container uses primary",
            chipColors.contains("selectedContainerColor = MaterialTheme.colorScheme.primary"),
        )
        assertTrue(
            "selected chip label uses onPrimary",
            chipColors.contains("selectedLabelColor = MaterialTheme.colorScheme.onPrimary"),
        )
        assertTrue(
            "selected chip leading icon uses onPrimary",
            chipColors.contains("selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimary"),
        )
        assertTrue(
            "unselected chip border uses outline",
            chipBorder.contains("borderColor = MaterialTheme.colorScheme.outline"),
        )
        assertTrue(
            "chip border width uses the hairline token",
            chipBorder.contains("borderWidth = PhoneDiarySpacing.Hairline"),
        )

        val auditToggle = functionBody(screen("screens/DiaryAuditParts.kt"), "private fun FilterToggle(")
        assertTrue("FilterToggle uses pdFilterChipColors", auditToggle.contains("colors = pdFilterChipColors()"))
        assertTrue("FilterToggle uses pdFilterChipBorder", auditToggle.contains("border = pdFilterChipBorder("))

        val codeKindChip = functionBody(screen("screens/OnboardingScreen.kt"), "private fun CodeKindChip(")
        assertTrue("CodeKindChip uses pdFilterChipColors", codeKindChip.contains("colors = pdFilterChipColors()"))
        assertTrue("CodeKindChip uses pdFilterChipBorder", codeKindChip.contains("border = pdFilterChipBorder("))
    }

    @Test
    fun `a callout and a banner are drawn from the badge's measured tones`() {
        val callout = body("fun PdCalloutBox(")
        val banner = body("fun PdStatusBanner(")
        listOf(callout, banner).forEach { component ->
            assertTrue("the tone resolves through pdBadgeColors", component.contains("pdBadgeColors(tone)"))
            assertTrue("the boundary is the tone's", component.contains("colors.border"))
        }
        assertTrue(
            "a banner carries the silhouette as well as the glyph",
            banner.contains("drawPdBadgeMark(tone.shape, colors.content)"),
        )
        assertTrue(
            "a banner's title is a heading, not merely larger type",
            banner.contains("SectionHeading("),
        )
        assertTrue(
            "a callout announces only when it answers an action",
            callout.contains("if (announce) liveRegion = pdLiveRegion(tone)"),
        )
    }

    @Test
    fun `a banner can interrupt, and can carry the action that answers it`() {
        val banner = body("fun PdStatusBanner(")
        assertTrue(
            "standing state is not announced; a guard that has just gone off is",
            banner.contains("if (announce) liveRegion = pdLiveRegion(tone)"),
        )
        assertTrue(
            "the action belongs inside the banner that names the state, not beside it",
            banner.contains("if (action != null)"),
        )
        assertFalse(
            "a banner draws no control of its own — the caller names the verb",
            Regex("""\bPd(?:Primary|Secondary|Danger)Button\(""").containsMatchIn(banner),
        )
    }

    @Test
    fun `politeness follows the tone rather than the call site`() {
        assertEquals(LiveRegionMode.Assertive, pdLiveRegion(PdBadgeTone.Warn))
        assertEquals(LiveRegionMode.Assertive, pdLiveRegion(PdBadgeTone.Bad))
        assertEquals(LiveRegionMode.Polite, pdLiveRegion(PdBadgeTone.Ok))
        assertEquals(LiveRegionMode.Polite, pdLiveRegion(PdBadgeTone.Neutral))
        assertEquals(LiveRegionMode.Polite, pdLiveRegion(PdBadgeTone.Active))
    }

    // -----------------------------------------------------------------------
    // 6. The screens use the kit rather than a second drawing
    // -----------------------------------------------------------------------

    @Test
    fun `the v0_5 names delegate to the kit instead of drawing their own copy`() {
        val onboarding = codeOnly(mainSource("java/com/jeffers/phonediary/ui/OnboardingAccessibility.kt"))
        // The card's compatibility name left with its last caller; the button's is still in
        // use by the transfer screen, and it is a delegation rather than a second drawing.
        assertFalse(
            "WarmPaperCard was the kit's card under an older name, and one card needs one name",
            onboarding.contains("fun WarmPaperCard("),
        )
        assertTrue(
            "PrimaryAction is the kit's button under its older name",
            functionBody(onboarding, "fun PrimaryAction(").contains("PdPrimaryButton("),
        )
        assertFalse("the card's fill is drawn in one place", onboarding.contains("surfaceBright"))
    }

    @Test
    fun `the limits section draws its rows with the kit`() {
        val limits = screen("guard/LimitsSection.kt")
        assertTrue(limits.contains("PdLimitProgressRow("))
        assertTrue("the announced range comes from LimitsSummary", limits.contains("LimitsSummary.progress(row)"))
        assertFalse("the section no longer draws its own bar", limits.contains("LinearProgressIndicator("))
    }

    @Test
    fun `the collection screen draws consent cards and announces a failed read`() {
        val consent = screen("ConsentAccessSection.kt")
        assertTrue(consent.contains("PdConsentCard("))
        assertTrue("the rows still speak one sentence each", consent.contains("status = statusText(row)"))
        assertTrue("a failed read is a failure-toned callout", consent.contains("PdCalloutBox(sentence = message"))
        assertTrue("every category action still comes from the forward-only list", consent.contains("consentActionLabels("))
        assertFalse(consent.contains("Turn off"))
        assertFalse("a bare Button skips the floor", Regex("""(?<![A-Za-z])Button\(""").containsMatchIn(consent))
        // The disclosure gate was the last card this section drew itself: a Surface with a
        // chosen corner radius and a container colour. It is the kit's consent card now.
        assertFalse(
            "the section draws no card of its own",
            Regex("""(?<![A-Za-z])Surface\(""").containsMatchIn(consent),
        )
    }

    @Test
    fun `the block screen draws its chips and buttons from the kit`() {
        val block = screen("guard/BlockScreen.kt")
        val screenBody = functionBody(block, "fun BlockScreen(")
        assertTrue(screenBody.contains("PdReasonChipGroup("))
        assertTrue(screenBody.contains("PdPrimaryButton("))
        assertTrue(screenBody.contains("PdSecondaryButton("))
        assertFalse("the screen no longer draws chips or buttons of its own", screenBody.contains("FilterChip("))
        assertFalse(screenBody.contains("heightIn(min = 48.dp)"))
        assertEquals(
            "the chips and the ask button still answer to the status",
            2,
            Regex("""enabled = state\.request\.canSubmit""").findAll(screenBody).count(),
        )
    }

    @Test
    fun `the paired screen says its state in one banner and its consequence in one button`() {
        val paired = screen("screens/PairedHomeTab.kt")
        assertTrue(paired.contains("PdStatusBanner("))
        // The export/clear control moved with the flow into its own file in W02-26; the
        // destructive confirm is still the kit's danger button and still says what it does.
        val transfer = screen("screens/TransferBackupFlow.kt")
        assertTrue(transfer.contains("PdDangerButton(label = \"Export and clear\")"))
        assertTrue(
            "the check-in button can say it is working without changing into a second label",
            codeOnly(mainSource("java/com/jeffers/phonediary/screens/SyncNowSection.kt")).contains("loading = running"),
        )
        val push = codeOnly(mainSource("java/com/jeffers/phonediary/screens/PairedNoticeCards.kt"))
        assertTrue("the push note is a callout, not a paragraph", push.contains("PdCalloutBox("))
        assertTrue("the push control is the secondary weight", push.contains("PdSecondaryButton("))
    }
}
