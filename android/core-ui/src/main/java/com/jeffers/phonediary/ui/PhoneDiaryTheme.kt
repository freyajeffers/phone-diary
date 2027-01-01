package com.jeffers.phonediary.ui

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.LocalRippleThemeConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.RippleThemeConfiguration
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// The five modes Phone Diary draws in, and the vocabulary every screen uses to name a
// colour, a size, a gap or a corner.
//
// This file is composition, not colour: every literal lives in PhoneDiaryPalette.kt, and
// nothing here or on any screen may spell a hex value. A mode is a ColorScheme built from
// the palette, so adding one changes this file and no screen — which is the whole reason
// the palette and the schemes are separate.

/**
 * The five visual modes.
 *
 * [Light] and [Dark] are what the app follows today, from the system's own light/dark
 * answer; [Oled], [HcLight] and [HcDark] are the modes a parent can choose once the
 * appearance preference lands. They are built now, and measured now, so that preference
 * has nothing left to invent: a stored id is all it needs.
 *
 * [id] is the same string the portal stores in its `pd_theme` cookie and paints as
 * `theme-<id>`, so the two surfaces name a mode identically.
 */
enum class PhoneDiaryThemeMode(
    val id: String,
    val isDark: Boolean,
) {
    Light("light", false),
    Dark("dark", true),
    Oled("oled", true),
    HcLight("hc-light", false),
    HcDark("hc-dark", true),
    ;

    companion object {
        /** What the system's light/dark answer means before a parent has chosen. */
        fun forSystem(dark: Boolean): PhoneDiaryThemeMode = if (dark) Dark else Light

        /** The mode [id] names, or null for anything this build does not draw. */
        fun fromId(id: String?): PhoneDiaryThemeMode? = entries.firstOrNull { it.id == id }
    }
}

/** The light scheme: warm paper, sage actions, amber tertiary. */
val PhoneDiaryLightColors: ColorScheme = schemeOf(PhoneDiaryPalette.Light, dark = false)

/** The dark scheme: warm charcoal, a lifted sage, the same amber. */
val PhoneDiaryDarkColors: ColorScheme = schemeOf(PhoneDiaryPalette.Dark, dark = true)

/** True black, for a screen that is the only light in the room. */
val PhoneDiaryOledColors: ColorScheme = schemeOf(PhoneDiaryPalette.Oled, dark = true)

/** Black on white, with the action colours pushed to their deep ends. */
val PhoneDiaryHcLightColors: ColorScheme = schemeOf(PhoneDiaryPalette.HcLight, dark = false)

/** White on black, with the action colours lifted to pastels. */
val PhoneDiaryHcDarkColors: ColorScheme = schemeOf(PhoneDiaryPalette.HcDark, dark = true)

/** The palette behind [mode], for the roles Material 3 has no name for. */
fun phoneDiaryTokens(mode: PhoneDiaryThemeMode): PhoneDiaryModeColors =
    when (mode) {
        PhoneDiaryThemeMode.Light -> PhoneDiaryPalette.Light
        PhoneDiaryThemeMode.Dark -> PhoneDiaryPalette.Dark
        PhoneDiaryThemeMode.Oled -> PhoneDiaryPalette.Oled
        PhoneDiaryThemeMode.HcLight -> PhoneDiaryPalette.HcLight
        PhoneDiaryThemeMode.HcDark -> PhoneDiaryPalette.HcDark
    }

/** The Material 3 scheme for [mode]. */
fun phoneDiaryColorScheme(mode: PhoneDiaryThemeMode): ColorScheme =
    when (mode) {
        PhoneDiaryThemeMode.Light -> PhoneDiaryLightColors
        PhoneDiaryThemeMode.Dark -> PhoneDiaryDarkColors
        PhoneDiaryThemeMode.Oled -> PhoneDiaryOledColors
        PhoneDiaryThemeMode.HcLight -> PhoneDiaryHcLightColors
        PhoneDiaryThemeMode.HcDark -> PhoneDiaryHcDarkColors
    }

/**
 * Builds one mode's scheme from its palette.
 *
 * Every role is taken from [tokens] rather than from the baseline, so a role this build
 * has not styled keeps the Material default only where Material genuinely has no opinion
 * — and `PhoneDiaryThemeTest` fails if the scheme equals the baseline anywhere it matters.
 * The baseline is still the starting point because it fills roles Material added after
 * this file was written; those are named here too, one per line, so a new one is a
 * compile error rather than a colour nobody chose.
 */
private fun schemeOf(
    tokens: PhoneDiaryModeColors,
    dark: Boolean,
): ColorScheme {
    val baseline = if (dark) darkColorScheme() else lightColorScheme()
    return baseline.copy(
        primary = tokens.primary,
        onPrimary = tokens.onPrimary,
        primaryContainer = tokens.primaryContainer,
        onPrimaryContainer = tokens.onPrimaryContainer,
        inversePrimary = tokens.inversePrimary,
        secondary = tokens.secondary,
        onSecondary = tokens.onSecondary,
        secondaryContainer = tokens.secondaryContainer,
        onSecondaryContainer = tokens.onSecondaryContainer,
        tertiary = tokens.tertiary,
        onTertiary = tokens.onTertiary,
        tertiaryContainer = tokens.tertiaryContainer,
        onTertiaryContainer = tokens.onTertiaryContainer,
        background = tokens.background,
        onBackground = tokens.onBackground,
        surface = tokens.surface,
        onSurface = tokens.onSurface,
        surfaceVariant = tokens.surfaceVariant,
        onSurfaceVariant = tokens.onSurfaceVariant,
        surfaceTint = tokens.surfaceTint,
        inverseSurface = tokens.inverseSurface,
        inverseOnSurface = tokens.inverseOnSurface,
        error = tokens.error,
        onError = tokens.onError,
        errorContainer = tokens.errorContainer,
        onErrorContainer = tokens.onErrorContainer,
        outline = tokens.outline,
        outlineVariant = tokens.outlineVariant,
        scrim = tokens.scrim,
        surfaceBright = tokens.surfaceBright,
        surfaceDim = tokens.surfaceDim,
        surfaceContainer = tokens.surfaceContainer,
        surfaceContainerHigh = tokens.surfaceContainerHigh,
        surfaceContainerHighest = tokens.surfaceContainerHighest,
        surfaceContainerLow = tokens.surfaceContainerLow,
        surfaceContainerLowest = tokens.surfaceContainerLowest,
    )
}

/**
 * The roles Material 3 has no name for, in the mode being drawn.
 *
 * Success is the obvious one — M3 gives a colour to failure and nothing to its opposite,
 * so a screen that confirms something had to reach for a hex or for green-that-means-
 * something-else. The focus ring is here for a different reason: it is the action colour
 * everywhere today, and naming it means the one place a keyboard user looks cannot drift
 * from the one place a thumb presses.
 */
@Immutable
data class PhoneDiaryExtendedColors(
    val ok: Color,
    val onOk: Color,
    val okContainer: Color,
    val onOkContainer: Color,
    val focus: Color,
)

/** The extended roles for [mode]. */
fun phoneDiaryExtendedColors(mode: PhoneDiaryThemeMode): PhoneDiaryExtendedColors {
    val tokens = phoneDiaryTokens(mode)
    return PhoneDiaryExtendedColors(
        ok = tokens.ok,
        onOk = tokens.onOk,
        okContainer = tokens.okContainer,
        onOkContainer = tokens.onOkContainer,
        focus = tokens.focus,
    )
}

/**
 * The extended roles, in the theme. A screen reads
 * `LocalPhoneDiaryExtendedColors.current.ok`, never a palette value, so it follows the mode
 * like every Material role does. The default is light so a preview or a unit test that
 * renders a card outside the theme gets a legible colour rather than a crash.
 */
val LocalPhoneDiaryExtendedColors = staticCompositionLocalOf { phoneDiaryExtendedColors(PhoneDiaryThemeMode.Light) }

/**
 * The type scale: nine sizes, each one 1.2× the last.
 *
 * A modular scale rather than eight numbers chosen by feel, because the question a reader
 * asks of a long page — "is this a heading, or just a sentence that got louder?" — is
 * answered by the ratio between sizes, not by any one of them. 1.2 is small enough that
 * two neighbouring steps still read as one family and large enough that the step from body
 * to title is unmistakable.
 *
 * Rounding is to the nearest whole sp, so a step may be up to half a point off the exact
 * ratio; `PhoneDiaryThemeTest` measures that bound rather than trusting the table.
 */
object PhoneDiaryTypeScale {
    /** The ratio between neighbouring steps. */
    const val RATIO: Float = 1.2f

    val Caption: TextUnit = 10.sp
    val Label: TextUnit = 12.sp
    val Body: TextUnit = 14.sp
    val BodyLarge: TextUnit = 17.sp
    val Title: TextUnit = 21.sp
    val Headline: TextUnit = 25.sp
    val Display: TextUnit = 30.sp
    val DisplayLarge: TextUnit = 36.sp
    val DisplayXl: TextUnit = 43.sp
}

/**
 * One typographic step.
 *
 * Tabular figures are not decoration here. Every screen in this app puts numbers in a
 * sentence — minutes left, a revision, a count of opens — and in proportional figures a
 * countdown from 10 to 9 moves the sentence under the reader's eyes. `tnum` asks for
 * digits of equal advance, so the text stays put while the number changes.
 */
private fun step(
    size: TextUnit,
    weight: FontWeight,
    lineHeightRatio: Float,
): TextStyle =
    TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = weight,
        fontSize = size,
        lineHeight = (size.value * lineHeightRatio).sp,
        fontFeatureSettings = "tnum",
    )

/**
 * Material's fifteen slots, filled from the nine steps.
 *
 * The mapping is the ordinary one — displays are the largest steps, labels the smallest —
 * and body sits at 14sp because that is the size the app's paragraphs were already set in.
 */
val PhoneDiaryTypography: Typography =
    Typography(
        displayLarge = step(PhoneDiaryTypeScale.DisplayXl, FontWeight.Normal, 1.2f),
        displayMedium = step(PhoneDiaryTypeScale.DisplayLarge, FontWeight.Normal, 1.2f),
        displaySmall = step(PhoneDiaryTypeScale.Display, FontWeight.Normal, 1.2f),
        headlineLarge = step(PhoneDiaryTypeScale.Display, FontWeight.SemiBold, 1.2f),
        headlineMedium = step(PhoneDiaryTypeScale.Headline, FontWeight.SemiBold, 1.2f),
        headlineSmall = step(PhoneDiaryTypeScale.Title, FontWeight.SemiBold, 1.2f),
        titleLarge = step(PhoneDiaryTypeScale.Title, FontWeight.SemiBold, 1.25f),
        titleMedium = step(PhoneDiaryTypeScale.BodyLarge, FontWeight.SemiBold, 1.25f),
        titleSmall = step(PhoneDiaryTypeScale.Body, FontWeight.SemiBold, 1.25f),
        bodyLarge = step(PhoneDiaryTypeScale.BodyLarge, FontWeight.Normal, 1.45f),
        bodyMedium = step(PhoneDiaryTypeScale.Body, FontWeight.Normal, 1.45f),
        bodySmall = step(PhoneDiaryTypeScale.Label, FontWeight.Normal, 1.45f),
        labelLarge = step(PhoneDiaryTypeScale.Body, FontWeight.Medium, 1.45f),
        labelMedium = step(PhoneDiaryTypeScale.Label, FontWeight.Medium, 1.45f),
        labelSmall = step(PhoneDiaryTypeScale.Caption, FontWeight.Medium, 1.45f),
    )

/**
 * The spacing scale: a 4dp grid, doubled where a gap has to read as a break.
 *
 * Every gap in the app comes from here. A screen that spells `17.dp` is a screen that has
 * left the grid, and the eye reads a page laid out on one rhythm as calmer than the same
 * page with six near-misses.
 */
object PhoneDiarySpacing {
    /** A hairline: a rule or a border, never a gap between content. */
    val Hairline: Dp = 1.dp

    /** The smallest gap that still reads as a gap. */
    val Xs: Dp = 4.dp
    val Sm: Dp = 8.dp
    val Md: Dp = 12.dp
    val Lg: Dp = 16.dp

    /** A break between groups rather than between lines. */
    val Xl: Dp = 24.dp
    val Xxl: Dp = 32.dp
    val Xxxl: Dp = 48.dp
}

/**
 * The corner radii, on the same 4dp grid.
 *
 * [Pill] is the exception and is not a measurement: it asks for "as round as it goes",
 * which is why no button has to know how tall it is to be a pill.
 */
object PhoneDiaryRadii {
    val Sm: Dp = 4.dp
    val Md: Dp = 8.dp
    val Lg: Dp = 12.dp
    val Xl: Dp = 16.dp
    val Xxl: Dp = 24.dp

    /** Fully round: chips and pills. */
    val Pill: Dp = 999.dp
}

/** Material's five shape slots, filled from the radius scale. */
val PhoneDiaryShapes: Shapes =
    Shapes(
        extraSmall = RoundedCornerShape(PhoneDiaryRadii.Sm),
        small = RoundedCornerShape(PhoneDiaryRadii.Md),
        medium = RoundedCornerShape(PhoneDiaryRadii.Lg),
        large = RoundedCornerShape(PhoneDiaryRadii.Xl),
        extraLarge = RoundedCornerShape(PhoneDiaryRadii.Xxl),
    )

/**
 * The app's theme.
 *
 * Follows the system's light/dark setting by default — the v0.5.1 invariant — and takes a
 * [mode] once something asks for one. There is no third switch inside the app: a parent has
 * enough to configure without one, and the appearance preference that will call this with
 * OLED or a high-contrast mode is a preference, not a theme of its own.
 */
@Composable
fun PhoneDiaryTheme(
    mode: PhoneDiaryThemeMode = PhoneDiaryThemeMode.forSystem(isSystemInDarkTheme()),
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalPhoneDiaryExtendedColors provides phoneDiaryExtendedColors(mode)) {
        MaterialTheme(
            colorScheme = phoneDiaryColorScheme(mode),
            typography = PhoneDiaryTypography,
            shapes = PhoneDiaryShapes,
        ) {
            val focusColor = LocalPhoneDiaryExtendedColors.current.focus
            val haloColor = MaterialTheme.colorScheme.surface
            val focusIndication =
                remember(focusColor, haloColor) {
                    PhoneDiaryFocusIndication(
                        focusColor = focusColor,
                        haloColor = haloColor,
                    )
                }
            val rippleThemeConfiguration =
                remember {
                    RippleThemeConfiguration(
                        focus =
                            RippleThemeConfiguration.Focus.InsetRing(
                                outerStrokeInset = 0.dp,
                                outerStrokeWidth = PdComponentMetrics.FocusRingStroke,
                                innerStrokeInset = PdComponentMetrics.FocusRingStroke,
                                innerStrokeWidth = PdComponentMetrics.FocusRingHaloStroke,
                            ),
                    )
                }
            val rippleConfiguration =
                remember(focusColor, haloColor) {
                    RippleConfiguration(
                        focus =
                            RippleConfiguration.Focus.InsetRing(
                                outerStrokeColor = focusColor,
                                innerStrokeColor = haloColor,
                            ),
                    )
                }
            CompositionLocalProvider(
                LocalIndication provides focusIndication,
                LocalRippleThemeConfiguration provides rippleThemeConfiguration,
                LocalRippleConfiguration provides rippleConfiguration,
                content = content,
            )
        }
    }
}
