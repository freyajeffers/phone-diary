package com.jeffers.phonediary.ui

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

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
        val screen = functionBody(mainSource("java/com/jeffers/phonediary/MainActivity.kt"), "fun OnboardingScreen(")

        listOf("What is recorded", "What is kept", "Your agreement", "Pair this phone").forEach { title ->
            assertTrue(
                "\"$title\" should be a card title a screen reader can navigate to",
                screen.contains("WarmPaperCard(title = \"$title\")"),
            )
            assertFalse(
                "\"$title\" is a heading, not a paragraph: Text(...) cannot be navigated to",
                Regex("Text\\(\\s*\"${Regex.escape(title)}\"").containsMatchIn(screen),
            )
        }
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
        assertTrue(
            "the screen's primary action should carry the touch floor",
            screen.contains("PrimaryAction("),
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
            "a bare Button skips the floor; the screen uses PrimaryAction",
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
        // decision (WarmPaperCard draws it). A screen that reads `surfaceBright` itself is a
        // hand-rolled card, and the second card is where the heading and the merge get lost.
        val owners =
            File("src/main/java")
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .filter { codeOnly(it.readText()).contains("surfaceBright") }
                .map { it.name }
                .sorted()
                .toList()
        assertEquals(
            // The palette declares the role, the theme hands it to Material, and PdCard is
            // the one composable that draws it — WarmPaperCard is that card under its older
            // name, which is why OnboardingAccessibility.kt is no longer one of the homes.
            "surfaceBright belongs to the palette, the theme's declaration and to PdCard",
            listOf("PhoneDiaryComponents.kt", "PhoneDiaryPalette.kt", "PhoneDiaryTheme.kt"),
            owners,
        )
    }
}
