package com.jeffers.phonediary.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.moduleResFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * The status badge's contract.
 *
 * Five things are true of every badge, and each one is measured rather than described:
 *
 * 1. **Five tones, five silhouettes.** Shape is the channel that survives colour
 *    blindness, a monochrome print and forced-colors mode; two tones sharing a shape
 *    would leave that reader with a colour and nothing else.
 * 2. **The word is the label.** The row merges into one node, the shape and the glyph
 *    are decorative, and no screen announces "warning triangle" before its own name.
 * 3. **The label clears AAA and the glyph clears AA.** 5 modes x 5 tones = 25 containers,
 *    measured through the same `pdBadgeColors` the composable calls — a pure function,
 *    because this repository has no Compose test runtime and an unmeasured floor is a
 *    floor nobody keeps.
 * 4. **Every glyph exists.** The tone's drawable is a real generated vector on disk, not
 *    a name that renders as nothing.
 * 5. **No colour literal.** The badge reads roles, so a retuned mode is one file.
 *
 * What this cannot prove is how the badge *looks* on a handset; that needs a device. It
 * proves the three channels and the contrast cannot quietly go missing.
 */
class PhoneDiaryBadgesTest {
    // -----------------------------------------------------------------------
    // 1. The vocabulary
    // -----------------------------------------------------------------------

    @Test
    fun `five tones own five distinct shapes`() {
        assertEquals(5, PdBadgeTone.entries.size)
        assertEquals(5, PdBadgeShape.entries.size)
        val silhouettes = PdBadgeTone.entries.map { tone -> tone.shape }
        assertEquals(
            "no two tones may share a silhouette",
            5,
            silhouettes.toSet().size,
        )
    }

    @Test
    fun `every tone points at a drawable that exists on disk`() {
        val source = codeOnly(mainSource(BADGES_PATH))
        val icons = Regex("""(\w+)\(PdBadgeShape\.(\w+), R\.drawable\.(ic_pd_\w+)\)""")
        val declared = icons.findAll(source).toList()
        assertEquals("one declaration per tone", 5, declared.size)
        val toneNames = PdBadgeTone.entries.map { tone -> tone.name.uppercase() }
        val declaredNames = declared.map { match -> match.groupValues[1].uppercase() }
        assertEquals(
            "every tone is declared once",
            toneNames.sorted(),
            declaredNames.sorted(),
        )
        declared.forEach { match ->
            val file = moduleResFile("core-ui", "drawable/${match.groupValues[3]}.xml")
            assertTrue("${match.groupValues[3]} must be a generated drawable", file.isFile)
        }
        // Every one of the sixteen icons is available to a screen, even the ones this
        // card does not use yet: the drawing is the deliverable, not the call site.
        val iconsOnDisk =
            moduleResFile("core-ui", "drawable")
                .listFiles { file -> file.name.startsWith("ic_pd_") && file.extension == "xml" }
                .orEmpty()
        assertEquals(16, iconsOnDisk.size)
    }

    @Test
    fun `the shapes are five geometries, not five tints`() {
        val source = codeOnly(mainSource(BADGES_PATH))
        assertEquals(
            "each shape gets a branch of the mark",
            5,
            Regex("""PdBadgeShape\.(\w+) ->""").findAll(source).count(),
        )
        assertTrue("the mark is filled with the label's own ink", source.contains("drawPath(mark, color)"))
    }

    // -----------------------------------------------------------------------
    // 2. The three channels
    // -----------------------------------------------------------------------

    @Test
    fun `a badge is one accessibility node whose text is the label`() {
        val source = mainSource(BADGES_PATH)
        val badge = functionBody(source, "fun PdStatusBadge(")
        assertTrue(
            "the row merges its children so the shape and glyph are not announced",
            codeOnly(source).contains(".semantics(mergeDescendants = true) {"),
        )
        assertTrue(
            "static badges stay silent by default and dynamic callers opt into liveRegion",
            badge.contains("if (announce) liveRegion = pdLiveRegion(tone)"),
        )
        assertTrue("the glyph is decorative", badge.contains("contentDescription = null"))
        assertFalse(
            "the label is the text, never a second content description",
            badge.contains("contentDescription = label"),
        )
        assertTrue("the label is rendered as text", badge.contains("text = label"))
        assertTrue("the word is present", badge.contains("style = MaterialTheme.typography.labelMedium"))
    }

    @Test
    fun `an empty state keeps its sentence and hides its drawing`() {
        val empty = functionBody(mainSource(BADGES_PATH), "fun PdEmptyState(")
        assertTrue("the drawing is decorative", empty.contains("contentDescription = null"))
        assertTrue("the caller's sentence is the title", empty.contains("text = title"))
        assertTrue("an optional second sentence", empty.contains("if (body != null)"))
        assertTrue("the picture is a generated vector", empty.contains("painterResource(illustration)"))
        // Decorative art must not be the only copy: a screen with a picture and no words
        // would be a screen a screen reader cannot read.
        assertTrue(empty.contains("style = MaterialTheme.typography.bodyMedium"))
    }

    // -----------------------------------------------------------------------
    // 3. Contrast, measured across every mode
    // -----------------------------------------------------------------------

    @Test
    fun `every badge pair clears its floor in every mode`() {
        var measured = 0
        PhoneDiaryThemeMode.entries.forEach { mode ->
            val scheme: ColorScheme = phoneDiaryColorScheme(mode)
            val extended = phoneDiaryExtendedColors(mode)
            PdBadgeTone.entries.forEach { tone ->
                val colors = pdBadgeColors(tone, scheme, extended)
                val label = contrast(colors.content, colors.container)
                assertTrue(
                    "${mode.id}/$tone label measured ${ratio(label)}:1",
                    label >= AAA_TEXT - EPSILON,
                )
                val glyph = contrast(colors.icon, colors.container)
                assertTrue(
                    "${mode.id}/$tone glyph measured ${ratio(glyph)}:1",
                    glyph >= AA_NON_TEXT - EPSILON,
                )
                val edge = contrast(colors.border, scheme.surface)
                assertTrue(
                    "${mode.id}/$tone edge measured ${ratio(edge)}:1",
                    edge >= AA_NON_TEXT - EPSILON,
                )
                measured += 1
            }
        }
        assertEquals("5 modes x 5 tones", 25, measured)
    }

    @Test
    fun `the label ink is the reading ink, because tone-on-tone is not AAA everywhere`() {
        // The portal's soft containers are pale enough to carry their own ink; Android's
        // dark containers are not. This is the measurement that decided the difference,
        // kept so a future "make the label tone-coloured too" change has to argue with a
        // number rather than with a memory.
        val dark = phoneDiaryTokens(PhoneDiaryThemeMode.Dark)
        assertTrue(
            "tertiary ink on its own dark container is under AAA",
            contrast(dark.tertiary, dark.tertiaryContainer) < AAA_TEXT,
        )
        assertTrue(
            "so the badge uses onSurface, which clears it",
            contrast(dark.onSurface, dark.tertiaryContainer) >= AAA_TEXT,
        )
    }

    // -----------------------------------------------------------------------
    // 4. No colour literal
    // -----------------------------------------------------------------------

    @Test
    fun `the badge file carries no colour literal`() {
        val source = codeOnly(mainSource(BADGES_PATH))
        assertFalse("no Color(0x in the badge kit", source.contains("Color(0x"))
        assertFalse("no #RRGGBB string", Regex("""#[0-9A-Fa-f]{6,8}\b""").containsMatchIn(source))
    }

    // -----------------------------------------------------------------------

    /** WCAG 2.2 relative luminance: sRGB channels delinearised, then weighted. */
    private fun luminance(color: Color): Double {
        fun linear(channel: Float): Double {
            val value = channel.toDouble()
            return if (value <= 0.03928) value / 12.92 else ((value + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * linear(color.red) + 0.7152 * linear(color.green) + 0.0722 * linear(color.blue)
    }

    private fun contrast(
        foreground: Color,
        background: Color,
    ): Double {
        val first = luminance(foreground)
        val second = luminance(background)
        return (max(first, second) + 0.05) / (min(first, second) + 0.05)
    }

    private fun ratio(value: Double): String = "%.2f".format(Locale.ROOT, value)

    private companion object {
        const val BADGES_PATH = "java/com/jeffers/phonediary/ui/PhoneDiaryBadges.kt"

        /** The plan's number for badge text: AAA's 7:1 with room for a rendering difference. */
        const val AAA_TEXT = 7.74

        /** A glyph and a boundary are graphics, not text: 3:1 is the WCAG 1.4.11 floor. */
        const val AA_NON_TEXT = 3.0

        /** Float rounding alone can land a measured ratio a hair under its floor. */
        const val EPSILON = 1e-6
    }
}
