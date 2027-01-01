package com.jeffers.phonediary.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.mainSourceFile
import com.jeffers.phonediary.stringResources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * The theme's contract, in five parts:
 *
 * 1. the five modes are the five the portal names, and each one really is its own scheme;
 * 2. the surfaces are the values the plan names — #FBFAF8 in light, #16171A in dark, true
 *    black in OLED, and the extremes in the high-contrast pair;
 * 3. every one of the 170 text and boundary pairs the app can draw clears its WCAG floor,
 *    measured rather than assumed;
 * 4. the type scale is modular, carries tabular figures, and the spacing and radius tokens
 *    sit on a 4dp grid;
 * 5. no screen smuggles in its own colour literal, because one hardcoded hex is enough to
 *    make a mode stop working on one screen only.
 */
class PhoneDiaryThemeTest {
    @Test
    fun `the five modes are the five the portal names`() {
        assertEquals(5, PhoneDiaryThemeMode.entries.size)
        assertEquals(
            listOf("light", "dark", "oled", "hc-light", "hc-dark"),
            PhoneDiaryThemeMode.entries.map { it.id },
        )
        PhoneDiaryThemeMode.entries.forEach { mode ->
            assertEquals("the id round-trips", mode, PhoneDiaryThemeMode.fromId(mode.id))
        }
        assertNull("an unknown id is not a mode", PhoneDiaryThemeMode.fromId("neon"))
        assertNull(PhoneDiaryThemeMode.fromId(null))
        // The system's answer means light or dark — never one of the three a parent picks.
        assertEquals(PhoneDiaryThemeMode.Dark, PhoneDiaryThemeMode.forSystem(dark = true))
        assertEquals(PhoneDiaryThemeMode.Light, PhoneDiaryThemeMode.forSystem(dark = false))
        assertTrue(PhoneDiaryThemeMode.Oled.isDark)
        assertTrue(PhoneDiaryThemeMode.HcDark.isDark)
        assertFalse(PhoneDiaryThemeMode.HcLight.isDark)
    }

    @Test
    fun `each mode selects its own scheme`() {
        val expected =
            mapOf(
                PhoneDiaryThemeMode.Light to PhoneDiaryLightColors,
                PhoneDiaryThemeMode.Dark to PhoneDiaryDarkColors,
                PhoneDiaryThemeMode.Oled to PhoneDiaryOledColors,
                PhoneDiaryThemeMode.HcLight to PhoneDiaryHcLightColors,
                PhoneDiaryThemeMode.HcDark to PhoneDiaryHcDarkColors,
            )
        expected.forEach { (mode, scheme) ->
            assertEquals("${mode.id} background", scheme.background, phoneDiaryColorScheme(mode).background)
            assertEquals("${mode.id} primary", scheme.primary, phoneDiaryColorScheme(mode).primary)
        }
        // Five modes that really are five: OLED and HC-Dark share true black by design, so
        // the identity is the triple (page, action, attention) rather than the page alone.
        val identities = expected.values.map { listOf(it.background, it.primary, it.tertiary) }
        assertEquals(5, identities.toSet().size)
        val backgrounds = expected.values.map { it.background }
        assertEquals(4, backgrounds.toSet().size)
        assertEquals(PhoneDiaryOledColors.background, PhoneDiaryHcDarkColors.background)
    }

    @Test
    fun `light mode is the warm paper and sage the plan names`() {
        val scheme = PhoneDiaryLightColors
        assertColor("background", 0xFFFBFAF8, scheme.background)
        assertColor("surface", 0xFFF7F4EE, scheme.surface)
        assertColor("surfaceContainerLow", 0xFFFAF8F5, scheme.surfaceContainerLow)
        assertColor("surfaceContainerLowest", 0xFFFFFFFF, scheme.surfaceContainerLowest)
        assertColor("onBackground", 0xFF1C1B18, scheme.onBackground)
        assertColor("onSurface", 0xFF1C1B18, scheme.onSurface)
        assertColor("onSurfaceVariant", 0xFF575248, scheme.onSurfaceVariant)
        assertColor("primary", 0xFF2B6A58, scheme.primary)
        assertColor("tertiary (warm amber)", 0xFF8A5A1A, scheme.tertiary)
        assertColor("outline", 0xFF6F6A60, scheme.outline)
        // The rest of the roles the limits card actually draws: its track and neutral badge
        // sit on surfaceVariant, its fill on surfaceBright, and its failure badge names error.
        assertColor("surfaceVariant (bar track, neutral badge)", 0xFFEDE7DC, scheme.surfaceVariant)
        assertColor("surfaceBright (card fill)", 0xFFFFFEFB, scheme.surfaceBright)
        assertColor("error (failure badge ink)", 0xFF8C2F2F, scheme.error)
        assertColor("onError (failure button ink)", 0xFFFFFFFF, scheme.onError)
    }

    @Test
    fun `dark mode is the charcoal the portal shares and the ink the plan names`() {
        val scheme = PhoneDiaryDarkColors
        assertColor("background", 0xFF16171A, scheme.background)
        assertColor("surface", 0xFF1E1A14, scheme.surface)
        assertColor("onSurface", 0xFFEDE7DC, scheme.onSurface)
        assertColor("onSurfaceVariant", 0xFFB3AB9D, scheme.onSurfaceVariant)
        assertColor("primary", 0xFF7FC3AC, scheme.primary)
        // --accent-fg: #0b1f19 — the ink on the pale accent, in Dark, OLED and HC-Dark.
        assertColor("onPrimary (accent-fg)", 0xFF0B1F19, scheme.onPrimary)
        assertColor("tertiary (warm amber)", 0xFFD8A75C, scheme.tertiary)
        assertColor("outline", 0xFF8C8578, scheme.outline)
        assertColor("surfaceVariant (bar track, neutral badge)", 0xFF3A3428, scheme.surfaceVariant)
        assertColor("surfaceBright (card fill)", 0xFF3A342A, scheme.surfaceBright)
        assertColor("error (failure badge ink)", 0xFFE08585, scheme.error)
        assertColor("onError (failure button ink)", 0xFF330A0A, scheme.onError)
    }

    @Test
    fun `oled draws on true black and keeps the accent-fg ink`() {
        val scheme = PhoneDiaryOledColors
        assertColor("background", 0xFF000000, scheme.background)
        assertColor("surfaceDim", 0xFF000000, scheme.surfaceDim)
        assertColor("onBackground", 0xFFF2F1EE, scheme.onBackground)
        assertColor("onPrimary (accent-fg)", 0xFF0B1F19, scheme.onPrimary)
    }

    @Test
    fun `the high contrast modes are the extremes, not a tint`() {
        assertColor("hc-light background", 0xFFFFFFFF, PhoneDiaryHcLightColors.background)
        assertColor("hc-light ink", 0xFF000000, PhoneDiaryHcLightColors.onSurface)
        assertColor("hc-dark background", 0xFF000000, PhoneDiaryHcDarkColors.background)
        assertColor("hc-dark ink", 0xFFFFFFFF, PhoneDiaryHcDarkColors.onSurface)
        assertColor("hc-dark onPrimary (accent-fg)", 0xFF0B1F19, PhoneDiaryHcDarkColors.onPrimary)
    }

    @Test
    fun `all 170 contrast pairs clear their WCAG floors`() {
        val modes = modes()
        assertEquals("34 pairs across five modes", 34 * 5, modes.size * PAIRS.size)
        var measured = 0
        modes.forEach { (name, scheme) ->
            PAIRS.forEach { pair ->
                val ratio = contrast(pair.foreground(scheme), pair.background(scheme))
                measured += 1
                assertTrue(
                    "$name: ${pair.label} measured ${ratioText(ratio)}:1, below ${pair.floor}:1",
                    ratio + EPSILON >= pair.floor,
                )
            }
        }
        // The number the plan claims is a count of measurements, not of intentions.
        assertEquals(170, measured)
    }

    @Test
    fun `the extended roles are measured too`() {
        modes().forEach { (name, scheme) ->
            val extended = phoneDiaryExtendedColors(modeNamed(name))
            assertTrue(
                "$name: text on the success fill measured " +
                    ratioText(contrast(extended.onOk, extended.ok)) + ":1",
                contrast(extended.onOk, extended.ok) >= AA_TEXT,
            )
            assertTrue(
                "$name: text on the success container measured " +
                    ratioText(contrast(extended.onOkContainer, extended.okContainer)) + ":1",
                contrast(extended.onOkContainer, extended.okContainer) >= AA_TEXT,
            )
            // A focus ring is a boundary: 3:1 against what it is drawn on, both surfaces.
            assertTrue(
                "$name: focus ring on background",
                contrast(extended.focus, scheme.background) >= AA_NON_TEXT,
            )
            assertTrue(
                "$name: focus ring on surface",
                contrast(extended.focus, scheme.surface) >= AA_NON_TEXT,
            )
        }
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
        assertNotEquals(lightColorScheme().scrim, PhoneDiaryLightColors.scrim)
    }

    @Test
    fun `the type scale is modular and every slot sets tabular figures`() {
        val steps = scaleSteps()
        assertEquals("nine steps", 9, steps.size)
        assertEquals(PhoneDiaryTypeScale.RATIO, 1.2f, 0.0f)
        // Each step is the base times the ratio to its own power, rounded to whole sp: the
        // ladder is closed-form, so rounding never accumulates from one step to the next.
        steps.forEachIndexed { index, step ->
            val power = index - 1 // Caption is one step below the 12sp base.
            val exact = BASE_SP * PhoneDiaryTypeScale.RATIO.toDouble().pow(power)
            assertTrue(
                "step $index is ${step.value}sp; the scale's ${ratioText(exact)}sp rounds to " +
                    "${exact.toLong()}sp or ${Math.ceil(exact).toLong()}sp",
                abs(step.value - exact) <= 0.5 + EPSILON,
            )
        }
        steps.zipWithNext().forEach { (smaller, larger) ->
            assertTrue("steps must grow: ${smaller.value} → ${larger.value}", larger.value > smaller.value)
        }

        val slots = typographySlots()
        assertEquals("every Material slot is filled", 15, slots.size)
        slots.forEach { (name, style) ->
            assertEquals("$name should carry tabular figures", "tnum", style.fontFeatureSettings)
            assertTrue("$name should name a size", style.fontSize != TextUnit.Unspecified)
            assertTrue(
                "$name: line height must leave room for descenders",
                style.lineHeight.value >= style.fontSize.value * 1.2f,
            )
        }
        assertEquals(PhoneDiaryTypeScale.Body, PhoneDiaryTypography.bodyMedium.fontSize)
        assertEquals(PhoneDiaryTypeScale.Caption, PhoneDiaryTypography.labelSmall.fontSize)
        assertEquals(PhoneDiaryTypeScale.DisplayXl, PhoneDiaryTypography.displayLarge.fontSize)
    }

    @Test
    fun `the spacing and radius tokens sit on a 4dp grid`() {
        val spacing = spacingValues()
        assertTrue("the spacing scale should have at least six steps", spacing.size >= 6)
        spacing.forEach { (name, value) ->
            // A hairline is a rule, not a gap: it is deliberately off the grid.
            if (name == "Hairline") return@forEach
            assertTrue(
                "spacing $name is ${value.value}dp, off the 4dp grid",
                value.value > 0f && value.value % 4f == 0f,
            )
        }
        radiusValues().forEach { (name, value) ->
            if (name == "Pill") return@forEach
            assertTrue("radius $name is ${value.value}dp, off the 4dp grid", value.value % 4f == 0f)
        }
        assertEquals("a pill is round whatever its height", 999f, PhoneDiaryRadii.Pill.value, 0.0f)
        // Material's shapes are built from those radii rather than from numbers at the call
        // site: five slots, all round-cornered.
        listOf(
            PhoneDiaryShapes.extraSmall,
            PhoneDiaryShapes.small,
            PhoneDiaryShapes.medium,
            PhoneDiaryShapes.large,
            PhoneDiaryShapes.extraLarge,
        ).forEach { shape ->
            assertNotNull(shape)
            assertTrue("${shape.javaClass.simpleName} is not a rounded corner", shape is RoundedCornerShape)
        }
    }

    @Test
    fun `no screen carries its own colour literal`() {
        THEME_FILES.forEach { name ->
            assertTrue(
                "the theme file $name is the palette's home",
                mainSourceFile("java/com/jeffers/phonediary/ui/$name").isFile,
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
        val source = mainSource("java/com/jeffers/phonediary/guard/LimitsSection.kt")
        val strings = stringResources()

        val used = Regex("R\\.string\\.(\\w+)").findAll(source).map { it.groupValues[1] }.toSet()
        assertTrue("LimitsSection should read its copy from string resources, found none", used.isNotEmpty())
        used.forEach { name ->
            assertTrue("strings.xml has no <string name=\"$name\">", strings.contains("name=\"$name\""))
        }
        // `onSurface` is a prefix of `onSurfaceVariant`, so a substring would pass on a screen
        // that never asked for the ink it draws with. Match whole roles and pin the one this
        // file paints with: the heading, the row sentence and the empty title are the kit's,
        // and a second role here would mean the screen is re-deciding the kit.
        val roles = Regex("MaterialTheme\\.colorScheme\\.(\\w+)").findAll(source).map { it.groupValues[1] }.toSet()
        assertEquals(
            "LimitsSection should paint its own words in onSurfaceVariant, found $roles",
            setOf("onSurfaceVariant"),
            roles,
        )

        // The ink for the heading, the row sentence and the empty title comes from the kit,
        // not from this file; a component that drew them in a decorative role would leave
        // the screen looking right only while the kit happened to be right. The check is
        // scoped to each declaration, so another component's use of onSurface cannot stand
        // in for the one this screen needs.
        listOf(
            "java/com/jeffers/phonediary/ui/OnboardingAccessibility.kt" to "SectionHeading",
            "java/com/jeffers/phonediary/ui/PhoneDiaryComponents.kt" to "PdLimitProgressRow",
            "java/com/jeffers/phonediary/ui/PhoneDiaryBadges.kt" to "PdEmptyState",
        ).forEach { (path, component) ->
            val declaration = bodyOf(mainSource(path), component)
            val body = requireNotNull(declaration) { "$component not found in $path" }
            assertTrue(
                "$component should draw its text in onSurface",
                Regex("MaterialTheme\\.colorScheme\\.onSurface\\b").containsMatchIn(body),
            )
        }
        assertTrue("LimitsSection must not carry a colour literal", !source.contains("Color(0x"))
        assertTrue(
            "a quoted Text(\"...\") argument is copy that escaped strings.xml",
            !Regex("Text\\(\\s*\"").containsMatchIn(source),
        )
    }

    @Test
    fun `forSystem resolves high contrast modes when system contrast is active`() {
        assertEquals(PhoneDiaryThemeMode.Light, PhoneDiaryThemeMode.forSystem(dark = false, highContrast = false))
        assertEquals(PhoneDiaryThemeMode.Dark, PhoneDiaryThemeMode.forSystem(dark = true, highContrast = false))
        assertEquals(PhoneDiaryThemeMode.HcLight, PhoneDiaryThemeMode.forSystem(dark = false, highContrast = true))
        assertEquals(PhoneDiaryThemeMode.HcDark, PhoneDiaryThemeMode.forSystem(dark = true, highContrast = true))

        assertFalse(PhoneDiaryThemeMode.isHighContrast(0f))
        assertFalse(PhoneDiaryThemeMode.isHighContrast(0.49f))
        assertTrue(PhoneDiaryThemeMode.isHighContrast(0.5f))
        assertTrue(PhoneDiaryThemeMode.isHighContrast(1.0f))

        assertEquals(PhoneDiaryThemeMode.Light, PhoneDiaryThemeMode.forSystemContrast(dark = false, contrast = 0f))
        assertEquals(PhoneDiaryThemeMode.Dark, PhoneDiaryThemeMode.forSystemContrast(dark = true, contrast = 0.49f))
        assertEquals(PhoneDiaryThemeMode.HcLight, PhoneDiaryThemeMode.forSystemContrast(dark = false, contrast = 0.5f))
        assertEquals(PhoneDiaryThemeMode.HcDark, PhoneDiaryThemeMode.forSystemContrast(dark = true, contrast = 0.5f))
        assertEquals(PhoneDiaryThemeMode.HcDark, PhoneDiaryThemeMode.forSystemContrast(dark = true, contrast = 1.0f))
    }

    @Test
    fun `appearance preference tokens round-trip and resolve across system contrast and explicit modes`() {
        assertEquals(AppearancePreferences.SYSTEM_ID, AppearancePreferences.serializeMode(null))
        assertNull(AppearancePreferences.parseMode(null))
        assertNull(AppearancePreferences.parseMode(AppearancePreferences.SYSTEM_ID))
        assertNull(AppearancePreferences.parseMode("unknown-mode"))

        PhoneDiaryThemeMode.entries.forEach { mode ->
            val serialized = AppearancePreferences.serializeMode(mode)
            assertEquals(mode.id, serialized)
            assertEquals("stored ${mode.id} round-trips", mode, AppearancePreferences.parseMode(serialized))
        }

        // System preference follows dark mode and API 34+ contrast threshold.
        assertEquals(
            PhoneDiaryThemeMode.Light,
            AppearancePreferences.resolveMode(AppearancePreferences.SYSTEM_ID, dark = false, systemContrast = 0f),
        )
        assertEquals(
            PhoneDiaryThemeMode.Dark,
            AppearancePreferences.resolveMode(AppearancePreferences.SYSTEM_ID, dark = true, systemContrast = 0f),
        )
        assertEquals(
            PhoneDiaryThemeMode.HcLight,
            AppearancePreferences.resolveMode(AppearancePreferences.SYSTEM_ID, dark = false, systemContrast = 0.5f),
        )
        assertEquals(
            PhoneDiaryThemeMode.HcDark,
            AppearancePreferences.resolveMode(AppearancePreferences.SYSTEM_ID, dark = true, systemContrast = 1.0f),
        )

        // Explicit modes override system contrast.
        assertEquals(
            PhoneDiaryThemeMode.Oled,
            AppearancePreferences.resolveMode(PhoneDiaryThemeMode.Oled.id, dark = false, systemContrast = 1.0f),
        )
        assertEquals(
            PhoneDiaryThemeMode.HcLight,
            AppearancePreferences.resolveMode(PhoneDiaryThemeMode.HcLight.id, dark = true, systemContrast = 0f),
        )
        assertEquals(
            PhoneDiaryThemeMode.HcDark,
            AppearancePreferences.resolveMode(PhoneDiaryThemeMode.HcDark.id, dark = false, systemContrast = 0f),
        )

        // Settings option mapping: High Contrast follows system dark mode; OLED selects Oled.
        assertEquals(AppearanceOption.System, AppearancePreferences.optionFor(AppearancePreferences.SYSTEM_ID))
        assertEquals(AppearanceOption.HighContrast, AppearancePreferences.optionFor(PhoneDiaryThemeMode.HcLight.id))
        assertEquals(AppearanceOption.HighContrast, AppearancePreferences.optionFor(PhoneDiaryThemeMode.HcDark.id))
        assertEquals(AppearanceOption.Oled, AppearancePreferences.optionFor(PhoneDiaryThemeMode.Oled.id))

        assertNull(AppearancePreferences.modeFor(AppearanceOption.System, dark = false))
        assertNull(AppearancePreferences.modeFor(AppearanceOption.System, dark = true))
        assertEquals(PhoneDiaryThemeMode.HcLight, AppearancePreferences.modeFor(AppearanceOption.HighContrast, dark = false))
        assertEquals(PhoneDiaryThemeMode.HcDark, AppearancePreferences.modeFor(AppearanceOption.HighContrast, dark = true))
        assertEquals(PhoneDiaryThemeMode.Oled, AppearancePreferences.modeFor(AppearanceOption.Oled, dark = false))
        assertEquals(PhoneDiaryThemeMode.Oled, AppearancePreferences.modeFor(AppearanceOption.Oled, dark = true))
    }

    @Test
    fun `compose activities apply PhoneDiaryTheme and CaptureLogActivity exposes heading and empty state`() {
        val main = mainSource("java/com/jeffers/phonediary/MainActivity.kt")
        val block = mainSource("java/com/jeffers/phonediary/guard/BlockActivity.kt")
        val captureLog = mainSource("java/com/jeffers/phonediary/CaptureLogActivity.kt")
        val settingsTab = mainSource("java/com/jeffers/phonediary/screens/PairedSettingsTab.kt")
        val appearanceCard = mainSource("java/com/jeffers/phonediary/screens/AppearanceCard.kt")

        listOf("MainActivity" to main, "BlockActivity" to block, "CaptureLogActivity" to captureLog).forEach { (name, src) ->
            assertTrue("$name must resolve theme mode via rememberPhoneDiaryThemeMode", src.contains("rememberPhoneDiaryThemeMode()"))
            assertTrue("$name must wrap AppSurface in PhoneDiaryTheme", src.contains("PhoneDiaryTheme("))
        }

        assertTrue("CaptureLogActivity must enable edge-to-edge", captureLog.contains("enableEdgeToEdge()"))
        assertTrue("CaptureLogActivity must use SectionHeading for TalkBack", captureLog.contains("SectionHeading("))
        assertTrue("CaptureLogActivity must render an empty state when records is empty", captureLog.contains("records.isEmpty()"))
        assertTrue("CaptureLogActivity must draw PdEmptyState", captureLog.contains("PdEmptyState("))
        assertTrue("PairedSettingsTab must display AppearanceCard", settingsTab.contains("AppearanceCard()"))
        assertTrue("AppearanceCard controls must enforce minimumTouchTarget()", appearanceCard.contains("minimumTouchTarget()"))
    }

    /** One pair the app can draw, with the floor WCAG 2.2 asks of it. */
    private class Pairing(
        val label: String,
        val foreground: (ColorScheme) -> Color,
        val background: (ColorScheme) -> Color,
        val floor: Double,
    )

    private fun modes(): List<Pair<String, ColorScheme>> {
        val modes = PhoneDiaryThemeMode.entries.map { it.id to phoneDiaryColorScheme(it) }
        return modes
    }

    private fun modeNamed(id: String): PhoneDiaryThemeMode {
        val mode = PhoneDiaryThemeMode.fromId(id)
        return mode ?: throw AssertionError("no mode $id")
    }

    /**
     * One top-level declaration's text, up to the next one.
     *
     * A file-level check would pass while the specific component a screen draws regressed,
     * because the kit has other callers of the same ink. Splitting at the next `fun` keeps
     * the assertion on the declaration the section actually names.
     */
    private fun bodyOf(
        source: String,
        functionName: String,
    ): String? {
        val start = Regex("(?m)^fun ${Regex.escape(functionName)}\\b").find(source) ?: return null
        val next = Regex("(?m)^fun \\w").find(source, start.range.first + 1)
        return source.substring(start.range.first, next?.range?.first ?: source.length)
    }

    private fun scaleSteps(): List<TextUnit> {
        val steps =
            listOf(
                PhoneDiaryTypeScale.Caption,
                PhoneDiaryTypeScale.Label,
                PhoneDiaryTypeScale.Body,
                PhoneDiaryTypeScale.BodyLarge,
                PhoneDiaryTypeScale.Title,
                PhoneDiaryTypeScale.Headline,
                PhoneDiaryTypeScale.Display,
                PhoneDiaryTypeScale.DisplayLarge,
                PhoneDiaryTypeScale.DisplayXl,
            )
        return steps
    }

    private fun typographySlots(typography: Typography = PhoneDiaryTypography): List<Pair<String, TextStyle>> {
        val slots =
            listOf(
                "displayLarge" to typography.displayLarge,
                "displayMedium" to typography.displayMedium,
                "displaySmall" to typography.displaySmall,
                "headlineLarge" to typography.headlineLarge,
                "headlineMedium" to typography.headlineMedium,
                "headlineSmall" to typography.headlineSmall,
                "titleLarge" to typography.titleLarge,
                "titleMedium" to typography.titleMedium,
                "titleSmall" to typography.titleSmall,
                "bodyLarge" to typography.bodyLarge,
                "bodyMedium" to typography.bodyMedium,
                "bodySmall" to typography.bodySmall,
                "labelLarge" to typography.labelLarge,
                "labelMedium" to typography.labelMedium,
                "labelSmall" to typography.labelSmall,
            )
        return slots
    }

    private fun spacingValues(): Map<String, Dp> {
        val spacing =
            mapOf(
                "Hairline" to PhoneDiarySpacing.Hairline,
                "Xs" to PhoneDiarySpacing.Xs,
                "Sm" to PhoneDiarySpacing.Sm,
                "Md" to PhoneDiarySpacing.Md,
                "Lg" to PhoneDiarySpacing.Lg,
                "Xl" to PhoneDiarySpacing.Xl,
                "Xxl" to PhoneDiarySpacing.Xxl,
                "Xxxl" to PhoneDiarySpacing.Xxxl,
            )
        return spacing
    }

    private fun radiusValues(): Map<String, Dp> {
        val radii =
            mapOf(
                "Sm" to PhoneDiaryRadii.Sm,
                "Md" to PhoneDiaryRadii.Md,
                "Lg" to PhoneDiaryRadii.Lg,
                "Xl" to PhoneDiaryRadii.Xl,
                "Xxl" to PhoneDiaryRadii.Xxl,
                "Pill" to PhoneDiaryRadii.Pill,
            )
        return radii
    }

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
        const val AAA_TEXT = 7.0
        const val AA_NON_TEXT = 3.0

        /** A measured ratio may land a hair under its floor from float rounding alone. */
        const val EPSILON = 1e-9

        /** The scale's base: [PhoneDiaryTypeScale.Label], the step round numbers round to. */
        const val BASE_SP = 12.0

        val THEME_FILES = setOf("PhoneDiaryPalette.kt", "PhoneDiaryTheme.kt")

        /**
         * The 34 pairs, times the five modes, is the 170 the plan claims.
         *
         * Every pair is one a screen can actually draw: body text on each surface, quiet
         * text on the pages that carry it, each container's own ink on its container, the
         * accent used as a link colour, the boundary that carries meaning, and the inverse
         * surface a snackbar draws on. The floors are WCAG 2.2's: 4.5:1 for ordinary text,
         * 7:1 for the AAA pairs that carry the reading, 3:1 for a boundary.
         */
        val PAIRS: List<Pairing> =
            listOf(
                Pairing("onSurface on surfaceContainerLowest", { it.onSurface }, { it.surfaceContainerLowest }, AA_TEXT),
                Pairing("onSurface on surfaceDim", { it.onSurface }, { it.surfaceDim }, AA_TEXT),
                Pairing("onSurface on surfaceVariant", { it.onSurface }, { it.surfaceVariant }, AA_TEXT),
                Pairing("onSurfaceVariant on surface", { it.onSurfaceVariant }, { it.surface }, AA_TEXT),
                Pairing("onSurfaceVariant on surfaceVariant", { it.onSurfaceVariant }, { it.surfaceVariant }, AA_TEXT),
                Pairing("onSurfaceVariant on surfaceContainer", { it.onSurfaceVariant }, { it.surfaceContainer }, AA_TEXT),
                Pairing(
                    "onSurfaceVariant on surfaceContainerHighest",
                    { it.onSurfaceVariant },
                    { it.surfaceContainerHighest },
                    AA_TEXT,
                ),
                Pairing("onSurfaceVariant on surfaceBright", { it.onSurfaceVariant }, { it.surfaceBright }, AA_TEXT),
                Pairing(
                    "onSurfaceVariant on surfaceContainerLowest",
                    { it.onSurfaceVariant },
                    { it.surfaceContainerLowest },
                    AA_TEXT,
                ),
                Pairing("primary on background", { it.primary }, { it.background }, AA_TEXT),
                Pairing("primary on surface", { it.primary }, { it.surface }, AA_TEXT),
                Pairing("primary on surfaceBright", { it.primary }, { it.surfaceBright }, AA_TEXT),
                Pairing("onBackground on background", { it.onBackground }, { it.background }, AAA_TEXT),
                Pairing("onSurface on surface", { it.onSurface }, { it.surface }, AAA_TEXT),
                Pairing("onSurface on surfaceContainer", { it.onSurface }, { it.surfaceContainer }, AAA_TEXT),
                Pairing(
                    "onSurface on surfaceContainerHighest",
                    { it.onSurface },
                    { it.surfaceContainerHighest },
                    AAA_TEXT,
                ),
                Pairing("onSurface on surfaceBright", { it.onSurface }, { it.surfaceBright }, AAA_TEXT),
                Pairing("onSurface on surfaceContainerHigh", { it.onSurface }, { it.surfaceContainerHigh }, AAA_TEXT),
                Pairing("onPrimary on primary", { it.onPrimary }, { it.primary }, AA_TEXT),
                Pairing(
                    "onPrimaryContainer on primaryContainer",
                    { it.onPrimaryContainer },
                    { it.primaryContainer },
                    AA_TEXT,
                ),
                Pairing("onSecondary on secondary", { it.onSecondary }, { it.secondary }, AA_TEXT),
                Pairing(
                    "onSecondaryContainer on secondaryContainer",
                    { it.onSecondaryContainer },
                    { it.secondaryContainer },
                    AA_TEXT,
                ),
                Pairing("onTertiary on tertiary", { it.onTertiary }, { it.tertiary }, AA_TEXT),
                Pairing(
                    "onTertiaryContainer on tertiaryContainer",
                    { it.onTertiaryContainer },
                    { it.tertiaryContainer },
                    AA_TEXT,
                ),
                Pairing("onError on error", { it.onError }, { it.error }, AA_TEXT),
                Pairing("onErrorContainer on errorContainer", { it.onErrorContainer }, { it.errorContainer }, AA_TEXT),
                Pairing("tertiary on background", { it.tertiary }, { it.background }, AA_TEXT),
                Pairing("tertiary on surface", { it.tertiary }, { it.surface }, AA_TEXT),
                Pairing("error on background", { it.error }, { it.background }, AA_TEXT),
                Pairing("error on surface", { it.error }, { it.surface }, AA_TEXT),
                Pairing("inverseOnSurface on inverseSurface", { it.inverseOnSurface }, { it.inverseSurface }, AA_TEXT),
                Pairing("inversePrimary on inverseSurface", { it.inversePrimary }, { it.inverseSurface }, AA_TEXT),
                Pairing("outline on surface", { it.outline }, { it.surface }, AA_NON_TEXT),
                Pairing("outline on background", { it.outline }, { it.background }, AA_NON_TEXT),
            )
    }
}
