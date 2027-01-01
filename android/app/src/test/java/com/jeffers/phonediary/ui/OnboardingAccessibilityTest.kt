package com.jeffers.phonediary.ui

import com.jeffers.phonediary.allMainSources
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The setup screen's accessibility contract, in the two parts a JVM test can hold:
 *
 * 1. the sentence a merged row speaks, which is arithmetic on strings and can be tested
 *    exactly;
 * 2. where the semantics are attached, which is structure and is therefore read out of
 *    the composables themselves — the same way `WindowThemeTest` reads the launch window
 *    out of the resource files.
 *
 * What this cannot prove is how TalkBack sounds on a handset; there is no Compose test
 * runtime here, and the child's phone holds a release-signed build. It proves the screen
 * cannot quietly lose a heading, a merge or the 48dp floor without a failing test.
 */
class OnboardingAccessibilityTest {
    @Test
    fun `the touch floor is forty-eight dp`() {
        assertEquals(48f, MinimumTouchTarget.value, 0f)
    }

    @Test
    fun `a summary speaks one sentence per part`() {
        assertEquals(
            "App usage. Which apps are in the foreground and for how long. Not enabled.",
            summarySpeech(
                "App usage",
                "Which apps are in the foreground and for how long.",
                "Not enabled.",
            ),
        )
    }

    @Test
    fun `a summary keeps a question mark, trims, and drops the parts that are empty`() {
        assertEquals(
            "Is usage access on? Yes.",
            summarySpeech(" ", "Is usage access on?", "", " Yes. "),
        )
    }

    @Test
    fun `a summary never doubles a full stop`() {
        assertEquals("One. Two.", summarySpeech("One.", "Two"))
    }

    @Test
    fun `a single part is the same sentence it would have been alone`() {
        assertEquals("Not enabled.", summarySpeech("Not enabled"))
    }

    @Test
    fun `the setup screen gives every section a heading and every action a floor`() {
        val screen = functionBody(mainSource("java/com/jeffers/phonediary/screens/OnboardingScreen.kt"), "fun OnboardingScreen(")

        listOf("What is recorded", "What is kept", "Your agreement").forEach { title ->
            assertTrue(
                "\"$title\" should be a card title a screen reader can navigate to",
                screen.contains("PdCard(title = \"$title\")"),
            )
            assertFalse(
                "\"$title\" is a heading, not a paragraph: Text(...) cannot be navigated to",
                Regex("Text\\(\\s*\"${Regex.escape(title)}\"").containsMatchIn(screen),
            )
        }
        assertTrue(
            "the pairing card keeps a heading in both ordinary and recovery modes",
            screen.contains("PdCard(title = if (recoveryMode) \"Recover this phone\" else \"Pair this phone\")"),
        )
        assertFalse(
            "the card has one name now: the compatibility name left with its last caller",
            screen.contains("WarmPaperCard("),
        )
        assertTrue(
            "the page title and the cards should be announced as headings",
            screen.contains("SectionHeading("),
        )
        assertTrue(
            "the disclosure should be a list of bullets rather than one block of text",
            screen.contains("BulletLine("),
        )
        assertFalse(
            "a bullet glyph belongs in BulletLine, where it is hidden from TalkBack",
            screen.contains("\"•"),
        )
        // The pairing controls moved to PairingActions.kt (the screen's function budget);
        // their floor and semantics are pinned where they now live, and this keeps the
        // screen itself from re-growing a second copy.
        val actions = functionBody(mainSource("java/com/jeffers/phonediary/screens/PairingActions.kt"), "internal fun PairingActions(")
        assertTrue(
            "the screen's primary action is the kit's button, which carries the floor",
            actions.contains("PdPrimaryButton("),
        )
        assertTrue(
            "and the cancel is the kit's outlined button, which carries it too",
            actions.contains("PdSecondaryButton("),
        )
        assertTrue(
            "the quiet action should carry the touch floor too",
            screen.contains("TextAction("),
        )
        assertTrue(
            "the consent tick is the largest target on the screen and must keep its floor",
            screen.contains("minimumTouchTarget()"),
        )
        assertFalse(
            "a bare Button skips the floor; the screen uses the kit's button",
            Regex("(?<![A-Za-z])Button\\(").containsMatchIn(screen),
        )
        assertFalse(
            "a bare TextButton skips the floor; the screen uses TextAction",
            Regex("(?<![A-Za-z])TextButton\\(").containsMatchIn(screen),
        )
        assertTrue(
            "the consent row must stay one focus stop with its full sentence as its name",
            screen.contains("contentDescription = CONSENT_LABEL"),
        )
    }

    @Test
    fun `pairing says it is working in the button rather than beside it`() {
        val actions = functionBody(mainSource("java/com/jeffers/phonediary/screens/PairingActions.kt"), "internal fun PairingActions(")

        // The kit's button owns the busy state: one control that disables itself and draws
        // its own spinner, instead of a button plus a second spinner the eye has to pair up.
        assertTrue(
            "the pairing button must say it is working through the kit's loading state",
            actions.contains("loading = state is PairState.Working"),
        )
        assertFalse(
            "a spinner beside the button is a second way of saying the same thing",
            actions.contains("CircularProgressIndicator("),
        )
    }

    @Test
    fun `the privacy guarantee is a toned block rather than the last paragraph`() {
        val main = mainSource("java/com/jeffers/phonediary/screens/OnboardingScreen.kt")
        val screen = functionBody(main, "fun OnboardingScreen(")
        val guaranteeBlock =
            main
                .substringAfter("private const val PRIVACY_GUARANTEE")
                .substringBefore("\n\n")

        assertTrue(
            "the media-capture promise should be drawn in the kit's calm tone",
            screen.contains("PdCalloutBox(sentence = PRIVACY_GUARANTEE, tone = PdBadgeTone.Ok)"),
        )
        assertTrue(
            "the guarantee is held once so the block and its test cannot drift",
            main.contains("private const val PRIVACY_GUARANTEE"),
        )
        assertTrue(
            "the guarantee must disclose child-accepted 30-second capture with visible indicators",
            guaranteeBlock.contains("30 seconds") &&
                guaranteeBlock.contains("visible system indicators") &&
                guaranteeBlock.contains("accept"),
        )
        assertFalse(
            "the guarantee must not claim the app cannot record audio, video, or screenshots",
            guaranteeBlock.contains("cannot record audio", ignoreCase = true) ||
                guaranteeBlock.contains("cannot take screenshots", ignoreCase = true),
        )
        assertFalse(
            "the guarantee is not an inline paragraph inside OnboardingScreen",
            screen.contains("You can see everything that is recorded."),
        )
    }

    @Test
    fun `the pairing field says what a code looks like before one is typed`() {
        val screen = functionBody(mainSource("java/com/jeffers/phonediary/screens/OnboardingScreen.kt"), "fun OnboardingScreen(")

        assertTrue(
            "an empty field says nothing today; the 8-character shape belongs under it",
            screen.contains("PairingCode.hint"),
        )
        assertTrue(
            "the diagnosis still wins once there is something to correct",
            screen.contains("diagnosis.sentence"),
        )
    }

    @Test
    fun `the shared components carry the semantics they promise`() {
        val components = mainSource("java/com/jeffers/phonediary/ui/OnboardingAccessibility.kt")

        assertTrue(
            "SectionHeading without heading() is a bold line a screen reader cannot reach",
            functionBody(components, "fun SectionHeading(").contains("heading()"),
        )
        val summary = functionBody(components, "fun SummaryBlock(")
        assertTrue("SummaryBlock must merge its children into one stop", summary.contains("mergeDescendants = true"))
        assertTrue("SummaryBlock must speak the sentence it was given", summary.contains("contentDescription = speech"))
        assertTrue(
            "BulletLine must hide the decorative glyph",
            functionBody(components, "fun BulletLine(").contains("clearAndSetSemantics"),
        )
        assertTrue(
            "the floor is applied through heightIn so a taller control stays taller",
            components.contains("heightIn(min = MinimumTouchTarget)"),
        )
        assertTrue(
            "TextAction must apply the touch floor",
            functionBody(components, "fun TextAction(").contains("minimumTouchTarget()"),
        )
        // PrimaryAction is a delegation now: the floor it promises belongs to the kit's
        // button, and `PhoneDiaryComponentsTest` holds that button to it.
        assertTrue(
            "PrimaryAction must delegate to the kit's button",
            functionBody(components, "fun PrimaryAction(").contains("PdPrimaryButton("),
        )
    }

    @Test
    fun `the card surface has two homes and no screen may pick one of its own`() {
        // The card fill is a theme decision (PhoneDiaryTheme names the role) and a component
        // decision (PdCard draws it). A screen that reads `surfaceBright` itself is a
        // hand-rolled card, and the second card is where the heading and the merge get lost.
        val owners =
            allMainSources()
                .filter { codeOnly(it.readText()).contains("surfaceBright") }
                .map { it.name }
                .sorted()
                .toList()
        assertEquals(
            // The palette declares the role, the theme hands it to Material, and PdCard is
            // the one composable that draws it — which is why neither the setup screen nor
            // the collection section is one of the homes.
            "surfaceBright belongs to the palette, the theme's declaration and to PdCard",
            listOf("PhoneDiaryComponents.kt", "PhoneDiaryPalette.kt", "PhoneDiaryTheme.kt"),
            owners,
        )
    }
}
