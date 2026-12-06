package com.jeffers.phonediary.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * The theme's contract, in three parts:
 *
 * 1. the tokens really are the warm-paper and sage values the plan names;
 * 2. every text pair the app can draw clears WCAG 2.2 AA, measured rather than assumed;
 * 3. no screen smuggles in its own colour literal or its own sentence, because one
 *    hardcoded hex is enough to make a mode stop working on one screen only.
 */
class PhoneDiaryThemeTest {
    @Test
    fun `light mode is warm paper with sage actions`() {
        val scheme = phoneDiaryColorScheme(dark = false)
        assertColor("background", 0xFFF7F4EE, scheme.background)
        assertColor("surface", 0xFFFAF8F5, scheme.surface)
        assertColor("surfaceContainerLowest", 0xFFFFFFFF, scheme.surfaceContainerLowest)
        assertColor("onBackground", 0xFF1C1B18, scheme.onBackground)
        assertColor("onSurface", 0xFF1C1B18, scheme.onSurface)
        assertColor("onSurfaceVariant", 0xFF5C574E, scheme.onSurfaceVariant)
        assertColor("primary", 0xFF2B6A58, scheme.primary)
        assertColor("tertiary", 0xFF8A5A1A, scheme.tertiary)
        assertColor("outline", 0xFF7C766B, scheme.outline)
    }

    @Test
    fun `dark mode is warm charcoal with a sage that reads on it`() {
        val scheme = phoneDiaryColorScheme(dark = true)
        assertColor("background", 0xFF17140F, scheme.background)
        assertColor("surface", 0xFF1E1A14, scheme.surface)
        assertColor("surfaceContainerLowest", 0xFF120F0B, scheme.surfaceContainerLowest)
        assertColor("onSurface", 0xFFEDE7DC, scheme.onSurface)
        assertColor("onSurfaceVariant", 0xFFB3AB9D, scheme.onSurfaceVariant)
        assertColor("primary", 0xFF7FC3AC, scheme.primary)
        assertColor("onPrimary", 0xFF0B1F19, scheme.onPrimary)
        assertColor("tertiary", 0xFFD8A75C, scheme.tertiary)
        assertColor("outline", 0xFF8C8578, scheme.outline)
    }

    @Test
    fun `dark mode selects the dark scheme`() {
        assertEquals(PhoneDiaryDarkColors.background, phoneDiaryColorScheme(dark = true).background)
    }

    @Test
    fun `light mode selects the light scheme`() {
        assertEquals(PhoneDiaryLightColors.background, phoneDiaryColorScheme(dark = false).background)
    }

    @Test
    fun `the theme is not the Material baseline`() {
        // The regression this guards: a screen that quietly reverts to lightColorScheme()
        // passes every contrast check above while losing the identity entirely.
        assertNotEquals(lightColorScheme().surface, PhoneDiaryLightColors.surface)
        assertNotEquals(lightColorScheme().primary, PhoneDiaryLightColors.primary)
        assertNotEquals(darkColorScheme().surface, PhoneDiaryDarkColors.surface)
        assertNotEquals(darkColorScheme().background, PhoneDiaryDarkColors.background)
        assertNotEquals(PhoneDiaryLightColors.background, PhoneDiaryDarkColors.background)
    }

    @Test
    fun `every text pair clears WCAG AA in both schemes`() {
        for ((name, scheme) in listOf("light" to PhoneDiaryLightColors, "dark" to PhoneDiaryDarkColors)) {
            textPairs(scheme).forEach { (label, foreground, background) ->
                val ratio = contrast(foreground, background)
                assertTrue(
                    "$name $label measured ${ratioText(ratio)}:1, below the 4.5:1 AA floor",
                    ratio >= AA_TEXT,
                )
            }
        }
    }

    @Test
    fun `meaningful outlines clear the non-text contrast floor`() {
        for ((name, scheme) in listOf("light" to PhoneDiaryLightColors, "dark" to PhoneDiaryDarkColors)) {
            // outlineVariant is a hairline and deliberately quieter: it may only ever be
            // decorative. outline is the one that can carry a boundary or a focus ring.
            listOf("surface" to scheme.surface, "background" to scheme.background).forEach { (label, behind) ->
                val ratio = contrast(scheme.outline, behind)
                assertTrue(
                    "$name outline on $label measured ${ratioText(ratio)}:1, below the 3:1 floor",
                    ratio >= AA_NON_TEXT,
                )
            }
        }
    }

    @Test
    fun `no screen carries its own colour literal`() {
        THEME_FILES.forEach { name ->
            assertTrue(
                "the theme file $name is the palette's home",
                File("src/main/java/com/jeffers/phonediary/ui/$name").isFile,
            )
        }
        val offenders =
            File("src/main/java")
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" && it.name !in THEME_FILES }
                .filter { it.readText().contains("Color(0x") }
                .map { it.path }
                .toList()
        assertTrue("colour literals belong in $THEME_FILES; also found in $offenders", offenders.isEmpty())
    }

    @Test
    fun `the limits section reads its copy from strings xml and its colours from the theme`() {
        val source = File("src/main/java/com/jeffers/phonediary/ui/LimitsSection.kt").readText()
        val strings = File("src/main/res/values/strings.xml").readText()

        val used = Regex("R\\.string\\.(\\w+)").findAll(source).map { it.groupValues[1] }.toSet()
        assertTrue("LimitsSection should read its copy from string resources, found none", used.isNotEmpty())
        used.forEach { name ->
            assertTrue("strings.xml has no <string name=\"$name\">", strings.contains("name=\"$name\""))
        }
        assertTrue(
            "LimitsSection should colour text with MaterialTheme.colorScheme roles",
            source.contains("MaterialTheme.colorScheme.onSurface"),
        )
        assertTrue("LimitsSection must not carry a colour literal", !source.contains("Color(0x"))
        assertTrue(
            "a quoted Text(\"...\") argument is copy that escaped strings.xml",
            !Regex("Text\\(\\s*\"").containsMatchIn(source),
        )
    }

    private fun textPairs(scheme: ColorScheme): List<Triple<String, Color, Color>> =
        listOf(
            Triple("onBackground on background", scheme.onBackground, scheme.background),
            Triple("onSurface on surface", scheme.onSurface, scheme.surface),
            Triple("onSurface on surfaceContainer", scheme.onSurface, scheme.surfaceContainer),
            Triple("onSurface on surfaceContainerHighest", scheme.onSurface, scheme.surfaceContainerHighest),
            Triple("onSurfaceVariant on surface", scheme.onSurfaceVariant, scheme.surface),
            Triple("onSurfaceVariant on surfaceVariant", scheme.onSurfaceVariant, scheme.surfaceVariant),
            Triple("onPrimary on primary", scheme.onPrimary, scheme.primary),
            Triple("onPrimaryContainer on primaryContainer", scheme.onPrimaryContainer, scheme.primaryContainer),
            Triple("onSecondary on secondary", scheme.onSecondary, scheme.secondary),
            Triple("onSecondaryContainer on secondaryContainer", scheme.onSecondaryContainer, scheme.secondaryContainer),
            Triple("onTertiary on tertiary", scheme.onTertiary, scheme.tertiary),
            Triple("onTertiaryContainer on tertiaryContainer", scheme.onTertiaryContainer, scheme.tertiaryContainer),
            Triple("onError on error", scheme.onError, scheme.error),
            Triple("onErrorContainer on errorContainer", scheme.onErrorContainer, scheme.errorContainer),
            Triple("primary as text on background", scheme.primary, scheme.background),
            Triple("primary as text on surface", scheme.primary, scheme.surface),
            // The warm-paper card (ui/OnboardingAccessibility.kt) draws on surfaceBright, so
            // every colour a card can put on it is measured here rather than assumed.
            Triple("onSurface on surfaceBright", scheme.onSurface, scheme.surfaceBright),
            Triple("onSurfaceVariant on surfaceBright", scheme.onSurfaceVariant, scheme.surfaceBright),
            Triple("primary as text on surfaceBright", scheme.primary, scheme.surfaceBright),
            Triple("error as text on surfaceBright", scheme.error, scheme.surfaceBright),
            Triple("inverseOnSurface on inverseSurface", scheme.inverseOnSurface, scheme.inverseSurface),
        )

    private fun assertColor(
        name: String,
        expected: Long,
        actual: Color,
    ) {
        val argb = actual.toArgb().toLong() and 0xFFFFFFFFL
        assertEquals("$name should be ${hex(expected)}", expected, argb)
    }

    private fun hex(value: Long): String = "0x" + value.toString(16).uppercase(Locale.ROOT)

    private fun ratioText(ratio: Double): String = "%.2f".format(Locale.ROOT, ratio)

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
        val a = luminance(foreground)
        val b = luminance(background)
        return (max(a, b) + 0.05) / (min(a, b) + 0.05)
    }

    private companion object {
        const val AA_TEXT = 4.5
        const val AA_NON_TEXT = 3.0
        val THEME_FILES = setOf("PhoneDiaryPalette.kt", "PhoneDiaryTheme.kt")
    }
}
