package com.jeffers.phonediary.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable

// The two schemes Phone Diary draws in, built from PhoneDiaryPalette.
//
// This file is composition, not colour: every literal lives in PhoneDiaryPalette.kt,
// and nothing here or on any screen may spell a hex value. W02-19's OLED and
// high-contrast modes are added as further ColorScheme values built from the same
// palette, so a new mode changes these two declarations and no screen.

/** The light scheme: warm paper, sage actions, amber tertiary. */
internal val PhoneDiaryLightColors: ColorScheme =
    lightColorScheme(
        primary = PhoneDiaryPalette.Sage,
        onPrimary = PhoneDiaryPalette.Card,
        primaryContainer = PhoneDiaryPalette.SagePale,
        onPrimaryContainer = PhoneDiaryPalette.SageDeep,
        inversePrimary = PhoneDiaryPalette.SagePale,
        secondary = PhoneDiaryPalette.SageQuiet,
        onSecondary = PhoneDiaryPalette.Card,
        secondaryContainer = PhoneDiaryPalette.SageQuietPale,
        onSecondaryContainer = PhoneDiaryPalette.OnSageQuietPale,
        tertiary = PhoneDiaryPalette.Amber,
        onTertiary = PhoneDiaryPalette.Card,
        tertiaryContainer = PhoneDiaryPalette.AmberPale,
        onTertiaryContainer = PhoneDiaryPalette.AmberDeep,
        background = PhoneDiaryPalette.Paper,
        onBackground = PhoneDiaryPalette.Ink,
        surface = PhoneDiaryPalette.PaperRaised,
        onSurface = PhoneDiaryPalette.Ink,
        surfaceVariant = PhoneDiaryPalette.PaperSunken,
        onSurfaceVariant = PhoneDiaryPalette.InkMuted,
        surfaceTint = PhoneDiaryPalette.Sage,
        inverseSurface = PhoneDiaryPalette.PaperInverse,
        inverseOnSurface = PhoneDiaryPalette.OnPaperInverse,
        error = PhoneDiaryPalette.Error,
        onError = PhoneDiaryPalette.OnError,
        errorContainer = PhoneDiaryPalette.ErrorPale,
        onErrorContainer = PhoneDiaryPalette.ErrorDeep,
        outline = PhoneDiaryPalette.Rule,
        outlineVariant = PhoneDiaryPalette.Hairline,
        surfaceDim = PhoneDiaryPalette.PaperDim,
        surfaceBright = PhoneDiaryPalette.PaperBright,
        surfaceContainerLowest = PhoneDiaryPalette.Card,
        surfaceContainerLow = PhoneDiaryPalette.PaperRaised,
        surfaceContainer = PhoneDiaryPalette.PaperContainer,
        surfaceContainerHigh = PhoneDiaryPalette.PaperContainerHigh,
        surfaceContainerHighest = PhoneDiaryPalette.PaperContainerHighest,
    )

/** The dark scheme: warm charcoal, lifted sage, the same amber. */
internal val PhoneDiaryDarkColors: ColorScheme =
    darkColorScheme(
        primary = PhoneDiaryPalette.SageLight,
        onPrimary = PhoneDiaryPalette.OnSageLight,
        primaryContainer = PhoneDiaryPalette.SageDeepNight,
        onPrimaryContainer = PhoneDiaryPalette.SagePaleNight,
        inversePrimary = PhoneDiaryPalette.Sage,
        secondary = PhoneDiaryPalette.SageQuietLight,
        onSecondary = PhoneDiaryPalette.OnSageQuietLight,
        secondaryContainer = PhoneDiaryPalette.SageQuietNight,
        onSecondaryContainer = PhoneDiaryPalette.OnSageQuietNight,
        tertiary = PhoneDiaryPalette.AmberLight,
        onTertiary = PhoneDiaryPalette.OnAmberLight,
        tertiaryContainer = PhoneDiaryPalette.AmberDeepNight,
        onTertiaryContainer = PhoneDiaryPalette.AmberPaleNight,
        background = PhoneDiaryPalette.Night,
        onBackground = PhoneDiaryPalette.Moon,
        surface = PhoneDiaryPalette.NightRaised,
        onSurface = PhoneDiaryPalette.Moon,
        surfaceVariant = PhoneDiaryPalette.NightSunken,
        onSurfaceVariant = PhoneDiaryPalette.MoonMuted,
        surfaceTint = PhoneDiaryPalette.SageLight,
        inverseSurface = PhoneDiaryPalette.Moon,
        inverseOnSurface = PhoneDiaryPalette.NightCard,
        error = PhoneDiaryPalette.ErrorLight,
        onError = PhoneDiaryPalette.OnErrorLight,
        errorContainer = PhoneDiaryPalette.ErrorPaleNight,
        onErrorContainer = PhoneDiaryPalette.OnErrorPaleNight,
        outline = PhoneDiaryPalette.NightRule,
        outlineVariant = PhoneDiaryPalette.NightHairline,
        surfaceDim = PhoneDiaryPalette.NightDim,
        surfaceBright = PhoneDiaryPalette.NightBright,
        surfaceContainerLowest = PhoneDiaryPalette.NightDim,
        surfaceContainerLow = PhoneDiaryPalette.NightRaised,
        surfaceContainer = PhoneDiaryPalette.NightContainer,
        surfaceContainerHigh = PhoneDiaryPalette.NightContainerHigh,
        surfaceContainerHighest = PhoneDiaryPalette.NightContainerHighest,
    )

/**
 * The app's theme. Follows the system's light/dark setting by default — the v0.5.1
 * invariant — and has no other switch: a parent has enough to configure without a
 * third preference inside the app.
 */
@Composable
fun PhoneDiaryTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = phoneDiaryColorScheme(dark = darkTheme),
        content = content,
    )
}

internal fun phoneDiaryColorScheme(dark: Boolean) = if (dark) PhoneDiaryDarkColors else PhoneDiaryLightColors
