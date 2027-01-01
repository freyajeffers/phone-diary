package com.jeffers.phonediary.ui

import androidx.compose.ui.graphics.Color

/**
 * Phone Diary's palette: five modes, one set of role names.
 *
 * Every colour literal in this app lives here. A screen names a Material role
 * (`MaterialTheme.colorScheme.onSurfaceVariant`), never a hex value, so the same screen
 * is legible in every mode and there is exactly one place to change when a mode is added
 * or retuned.
 *
 * The roles are declared once, in [PhoneDiaryModeColors], and each mode implements it, so
 * a mode that forgot `onTertiaryContainer` would not compile rather than silently
 * inheriting a Material baseline green. The values were chosen against measured contrast,
 * not by eye: `PhoneDiaryThemeTest` walks 34 pairs in each of the five modes — 170
 * measurements — and fails on any pair under its WCAG floor, while the portal's
 * `portal/test/theme-tokens.test.mjs` walks a matrix of the same size over the portal's
 * own tokens, so the two surfaces cannot drift apart on the number a reader depends on.
 *
 * WCAG 2.2 asks 4.5:1 of ordinary text, 7:1 for AAA, and 3:1 of a boundary that carries
 * meaning. `outlineVariant` clears 3:1 against `surfaceBright`, `surface`, and `background`
 * so default Material 3 component borders (such as unselected `FilterChip` outlines) and
 * schematic bands remain visible without per-screen overrides.
 */
interface PhoneDiaryModeColors {
    // --- Primary: the action colour.
    val primary: Color
    val onPrimary: Color
    val primaryContainer: Color
    val onPrimaryContainer: Color
    val inversePrimary: Color

    // --- Secondary: the quiet sage beside the action.
    val secondary: Color
    val onSecondary: Color
    val secondaryContainer: Color
    val onSecondaryContainer: Color

    // --- Tertiary: warm amber, for "something is close" — never for failure.
    val tertiary: Color
    val onTertiary: Color
    val tertiaryContainer: Color
    val onTertiaryContainer: Color

    // --- Artwork: the second parchment step a spot illustration's shadows use. It is
    // never text and never a boundary, so it carries no contrast floor; declaring it here
    // rather than in a drawable means the five modes stay the only place colour is chosen.
    val parchmentDeep: Color

    // --- Background and surfaces, from the page inward.
    val background: Color
    val onBackground: Color
    val surface: Color
    val onSurface: Color
    val surfaceVariant: Color
    val onSurfaceVariant: Color
    val surfaceTint: Color
    val inverseSurface: Color
    val inverseOnSurface: Color

    // --- Failure: a brick in the warm family, not a saturated warning red.
    val error: Color
    val onError: Color
    val errorContainer: Color
    val onErrorContainer: Color

    // --- Outlines. Both `outline` and `outlineVariant` clear 3:1 against surfaces.
    val outline: Color
    val outlineVariant: Color
    val scrim: Color

    // --- Surface steps Material 3 introduced: the ones that let a card sit on a page without a shadow.
    val surfaceBright: Color
    val surfaceDim: Color
    val surfaceContainer: Color
    val surfaceContainerHigh: Color
    val surfaceContainerHighest: Color
    val surfaceContainerLow: Color
    val surfaceContainerLowest: Color

    // --- Roles Material has no name for. Still design tokens, still measured.
    val ok: Color
    val onOk: Color
    val okContainer: Color
    val onOkContainer: Color
    val focus: Color
}

object PhoneDiaryPalette {
    /**
     * The light scheme: warm paper, sage actions, amber tertiary.
     *
     * The page is #FBFAF8 and a card is #FFFFFF — the pair the portal shares, so a parent
     * moving between the phone and the portal sees one product rather than two.
     */
    object Light : PhoneDiaryModeColors {
        // --- Primary: the action colour.
        override val primary = Color(0xFF2B6A58)
        override val onPrimary = Color(0xFFFFFFFF)
        override val primaryContainer = Color(0xFFD5E5DD)
        override val onPrimaryContainer = Color(0xFF14372C)
        override val inversePrimary = Color(0xFFD5E5DD)

        // --- Secondary: the quiet sage beside the action.
        override val secondary = Color(0xFF46685C)
        override val onSecondary = Color(0xFFFFFFFF)
        override val secondaryContainer = Color(0xFF46685C)
        override val onSecondaryContainer = Color(0xFFFFFFFF)

        // --- Tertiary: warm amber, for "something is close" — never for failure.
        override val tertiary = Color(0xFF8A5A1A)
        override val onTertiary = Color(0xFFFFFFFF)
        override val tertiaryContainer = Color(0xFFF2E2C6)

        // The deeper parchment an illustration's shadow shapes are drawn in; never text.
        override val parchmentDeep = Color(0xFFE4CFA8)
        override val onTertiaryContainer = Color(0xFF3A2505)

        // --- Background and surfaces, from the page inward.
        override val background = Color(0xFFFBFAF8)
        override val onBackground = Color(0xFF1C1B18)
        override val surface = Color(0xFFF7F4EE)
        override val onSurface = Color(0xFF1C1B18)
        override val surfaceVariant = Color(0xFFEDE7DC)
        override val onSurfaceVariant = Color(0xFF575248)
        override val surfaceTint = Color(0xFF2B6A58)
        override val inverseSurface = Color(0xFF31302B)
        override val inverseOnSurface = Color(0xFFF4F0E8)

        // --- Failure: a brick in the warm family, not a saturated warning red.
        override val error = Color(0xFF8C2F2F)
        override val onError = Color(0xFFFFFFFF)
        override val errorContainer = Color(0xFFF6DADA)
        override val onErrorContainer = Color(0xFF410E0E)

        // --- Outlines. Both `outline` and `outlineVariant` clear 3:1 against surfaces.
        override val outline = Color(0xFF6F6A60)
        override val outlineVariant = Color(0xFF8A8478)
        override val scrim = Color(0x66000000)

        // --- Surface steps Material 3 introduced: the ones that let a card sit on a page without a shadow.
        override val surfaceBright = Color(0xFFFFFEFB)
        override val surfaceDim = Color(0xFFE2DCD0)
        override val surfaceContainer = Color(0xFFF3EFE7)
        override val surfaceContainerHigh = Color(0xFFEFEAE1)
        override val surfaceContainerHighest = Color(0xFFE9E3D8)
        override val surfaceContainerLow = Color(0xFFFAF8F5)
        override val surfaceContainerLowest = Color(0xFFFFFFFF)

        // --- Roles Material has no name for. Still design tokens, still measured.
        override val ok = Color(0xFF2F6B3F)
        override val onOk = Color(0xFFFFFFFF)
        override val okContainer = Color(0xFFDCEDE1)
        override val onOkContainer = Color(0xFF10301C)
        override val focus = Color(0xFF2B6A58)
    }

    /**
     * The dark scheme: warm charcoal, a sage lifted until it reads as an action, the same
     * amber.
     *
     * The page is #16171A, the portal's dark background as well, and the text is #EDE7DC —
     * never pure white on charcoal.
     */
    object Dark : PhoneDiaryModeColors {
        // --- Primary: the action colour.
        override val primary = Color(0xFF7FC3AC)
        override val onPrimary = Color(0xFF0B1F19)
        override val primaryContainer = Color(0xFF284940)
        override val onPrimaryContainer = Color(0xFFB7E3D2)
        override val inversePrimary = Color(0xFF2B6A58)

        // --- Secondary: the quiet sage beside the action.
        override val secondary = Color(0xFFA9C6B8)
        override val onSecondary = Color(0xFF12332A)
        override val secondaryContainer = Color(0xFF8AAFA0)
        override val onSecondaryContainer = Color(0xFF0B1F19)

        // --- Tertiary: warm amber, for "something is close" — never for failure.
        override val tertiary = Color(0xFFD8A75C)
        override val onTertiary = Color(0xFF2A1D06)
        override val tertiaryContainer = Color(0xFF57401A)

        // The deeper parchment an illustration's shadow shapes are drawn in; never text.
        override val parchmentDeep = Color(0xFF4C4231)
        override val onTertiaryContainer = Color(0xFFF5DFB8)

        // --- Background and surfaces, from the page inward.
        override val background = Color(0xFF16171A)
        override val onBackground = Color(0xFFEDE7DC)
        override val surface = Color(0xFF1E1A14)
        override val onSurface = Color(0xFFEDE7DC)
        override val surfaceVariant = Color(0xFF3A3428)
        override val onSurfaceVariant = Color(0xFFB3AB9D)
        override val surfaceTint = Color(0xFF7FC3AC)
        override val inverseSurface = Color(0xFFEDE7DC)
        override val inverseOnSurface = Color(0xFF17140F)

        // --- Failure: a brick in the warm family, not a saturated warning red.
        override val error = Color(0xFFE08585)
        override val onError = Color(0xFF330A0A)
        override val errorContainer = Color(0xFF5A1F1F)
        override val onErrorContainer = Color(0xFFF7D9D9)

        // --- Outlines. Both `outline` and `outlineVariant` clear 3:1 against surfaces.
        override val outline = Color(0xFF8C8578)
        override val outlineVariant = Color(0xFF8C8578)
        override val scrim = Color(0x99000000)

        // --- Surface steps Material 3 introduced: the ones that let a card sit on a page without a shadow.
        override val surfaceBright = Color(0xFF3A342A)
        override val surfaceDim = Color(0xFF120F0B)
        override val surfaceContainer = Color(0xFF221E17)
        override val surfaceContainerHigh = Color(0xFF2C2720)
        override val surfaceContainerHighest = Color(0xFF363027)
        override val surfaceContainerLow = Color(0xFF1E1A14)
        override val surfaceContainerLowest = Color(0xFF120F0B)

        // --- Roles Material has no name for. Still design tokens, still measured.
        override val ok = Color(0xFF8FD4A8)
        override val onOk = Color(0xFF08210F)
        override val okContainer = Color(0xFF1E3A28)
        override val onOkContainer = Color(0xFFCFF3DC)
        override val focus = Color(0xFF7FC3AC)
    }

    /**
     * True black, for a screen that is the only light in the room.
     *
     * The steps above black are told apart by their edges and their ink rather than by a
     * wash the panel would not show, and the accent is lifted past the dark scheme's so the
     * primary button keeps its 4.5:1 against a page measuring zero.
     */
    object Oled : PhoneDiaryModeColors {
        // --- Primary: the action colour.
        override val primary = Color(0xFF8FD4BB)
        override val onPrimary = Color(0xFF0B1F19)
        override val primaryContainer = Color(0xFF123A2E)
        override val onPrimaryContainer = Color(0xFFBFF0DE)
        override val inversePrimary = Color(0xFF2B6A58)

        // --- Secondary: the quiet sage beside the action.
        override val secondary = Color(0xFFB7D3C5)
        override val onSecondary = Color(0xFF0E2A22)
        override val secondaryContainer = Color(0xFF7AA896)
        override val onSecondaryContainer = Color(0xFF0B1F19)

        // --- Tertiary: warm amber, for "something is close" — never for failure.
        override val tertiary = Color(0xFFE4B46A)
        override val onTertiary = Color(0xFF261A05)
        override val tertiaryContainer = Color(0xFF463317)

        // The deeper parchment an illustration's shadow shapes are drawn in; never text.
        override val parchmentDeep = Color(0xFF3A3327)
        override val onTertiaryContainer = Color(0xFFF7E3BE)

        // --- Background and surfaces, from the page inward.
        override val background = Color(0xFF000000)
        override val onBackground = Color(0xFFF2F1EE)
        override val surface = Color(0xFF0B0B0C)
        override val onSurface = Color(0xFFF2F1EE)
        override val surfaceVariant = Color(0xFF23201B)
        override val onSurfaceVariant = Color(0xFFB9B5AC)
        override val surfaceTint = Color(0xFF8FD4BB)
        override val inverseSurface = Color(0xFFF2F1EE)
        override val inverseOnSurface = Color(0xFF0B0B0C)

        // --- Failure: a brick in the warm family, not a saturated warning red.
        override val error = Color(0xFFF09A9A)
        override val onError = Color(0xFF2E0808)
        override val errorContainer = Color(0xFF4A1D1D)
        override val onErrorContainer = Color(0xFFFBDEDE)

        // --- Outlines. Both `outline` and `outlineVariant` clear 3:1 against surfaces.
        override val outline = Color(0xFFA9A499)
        override val outlineVariant = Color(0xFF7A756A)
        override val scrim = Color(0x99000000)

        // --- Surface steps Material 3 introduced: the ones that let a card sit on a page without a shadow.
        override val surfaceBright = Color(0xFF242426)
        override val surfaceDim = Color(0xFF000000)
        override val surfaceContainer = Color(0xFF101011)
        override val surfaceContainerHigh = Color(0xFF161618)
        override val surfaceContainerHighest = Color(0xFF1D1D1F)
        override val surfaceContainerLow = Color(0xFF0B0B0C)
        override val surfaceContainerLowest = Color(0xFF000000)

        // --- Roles Material has no name for. Still design tokens, still measured.
        override val ok = Color(0xFF9BE7AE)
        override val onOk = Color(0xFF052210)
        override val okContainer = Color(0xFF14351F)
        override val onOkContainer = Color(0xFFCFF3D8)
        override val focus = Color(0xFF8FD4BB)
    }

    /**
     * Light high contrast: black on white, with the action colours pushed to their deep
     * ends.
     *
     * Every pair here clears AA with room to spare — the tightest is 8.6:1 — and the
     * outline is #3A3A3A, so a border or a focus ring is visible at a glance rather than
     * only when looked for.
     */
    object HcLight : PhoneDiaryModeColors {
        // --- Primary: the action colour.
        override val primary = Color(0xFF00402F)
        override val onPrimary = Color(0xFFFFFFFF)
        override val primaryContainer = Color(0xFFD5EDE3)
        override val onPrimaryContainer = Color(0xFF00140D)
        override val inversePrimary = Color(0xFFD5EDE3)

        // --- Secondary: the quiet sage beside the action.
        override val secondary = Color(0xFF233F34)
        override val onSecondary = Color(0xFFFFFFFF)
        override val secondaryContainer = Color(0xFF233F34)
        override val onSecondaryContainer = Color(0xFFFFFFFF)

        // --- Tertiary: warm amber, for "something is close" — never for failure.
        override val tertiary = Color(0xFF5C3500)
        override val onTertiary = Color(0xFFFFFFFF)
        override val tertiaryContainer = Color(0xFFFBE7C6)

        // The deeper parchment an illustration's shadow shapes are drawn in; never text.
        override val parchmentDeep = Color(0xFFD8C6A4)
        override val onTertiaryContainer = Color(0xFF1F1100)

        // --- Background and surfaces, from the page inward.
        override val background = Color(0xFFFFFFFF)
        override val onBackground = Color(0xFF000000)
        override val surface = Color(0xFFFFFFFF)
        override val onSurface = Color(0xFF000000)
        override val surfaceVariant = Color(0xFFF0F0F0)
        override val onSurfaceVariant = Color(0xFF2E2E2E)
        override val surfaceTint = Color(0xFF00402F)
        override val inverseSurface = Color(0xFF000000)
        override val inverseOnSurface = Color(0xFFFFFFFF)

        // --- Failure: a brick in the warm family, not a saturated warning red.
        override val error = Color(0xFF7A1010)
        override val onError = Color(0xFFFFFFFF)
        override val errorContainer = Color(0xFFFBDCDC)
        override val onErrorContainer = Color(0xFF2A0000)

        // --- Outlines. Both `outline` and `outlineVariant` clear 3:1 against surfaces.
        override val outline = Color(0xFF3A3A3A)
        override val outlineVariant = Color(0xFF767676)
        override val scrim = Color(0x66000000)

        // --- Surface steps Material 3 introduced: the ones that let a card sit on a page without a shadow.
        override val surfaceBright = Color(0xFFFFFFFF)
        override val surfaceDim = Color(0xFFE0E0E0)
        override val surfaceContainer = Color(0xFFF5F5F5)
        override val surfaceContainerHigh = Color(0xFFEDEDED)
        override val surfaceContainerHighest = Color(0xFFE6E6E6)
        override val surfaceContainerLow = Color(0xFFFFFFFF)
        override val surfaceContainerLowest = Color(0xFFFFFFFF)

        // --- Roles Material has no name for. Still design tokens, still measured.
        override val ok = Color(0xFF0B4A22)
        override val onOk = Color(0xFFFFFFFF)
        override val okContainer = Color(0xFFD9F0DE)
        override val onOkContainer = Color(0xFF00230C)
        override val focus = Color(0xFF00402F)
    }

    /**
     * Dark high contrast: white on black, with the action colours lifted to pastels.
     *
     * The pale mint accent still carries #0B1F19 — the ink the plan names — at 13:1, so the
     * primary button is recognisably the same button in Dark, OLED and HC-Dark.
     */
    object HcDark : PhoneDiaryModeColors {
        // --- Primary: the action colour.
        override val primary = Color(0xFFA8F2D6)
        override val onPrimary = Color(0xFF0B1F19)
        override val primaryContainer = Color(0xFF00301F)
        override val onPrimaryContainer = Color(0xFFCFF7E8)
        override val inversePrimary = Color(0xFF00402F)

        // --- Secondary: the quiet sage beside the action.
        override val secondary = Color(0xFFD2E7DC)
        override val onSecondary = Color(0xFF001A12)
        override val secondaryContainer = Color(0xFF9ECBB8)
        override val onSecondaryContainer = Color(0xFF001A12)

        // --- Tertiary: warm amber, for "something is close" — never for failure.
        override val tertiary = Color(0xFFFFC46B)
        override val onTertiary = Color(0xFF1A1000)
        override val tertiaryContainer = Color(0xFF3A2600)

        // The deeper parchment an illustration's shadow shapes are drawn in; never text.
        override val parchmentDeep = Color(0xFF3C3C3C)
        override val onTertiaryContainer = Color(0xFFFFE0A8)

        // --- Background and surfaces, from the page inward.
        override val background = Color(0xFF000000)
        override val onBackground = Color(0xFFFFFFFF)
        override val surface = Color(0xFF000000)
        override val onSurface = Color(0xFFFFFFFF)
        override val surfaceVariant = Color(0xFF1F1F1F)
        override val onSurfaceVariant = Color(0xFFE4E4E4)
        override val surfaceTint = Color(0xFFA8F2D6)
        override val inverseSurface = Color(0xFFFFFFFF)
        override val inverseOnSurface = Color(0xFF000000)

        // --- Failure: a brick in the warm family, not a saturated warning red.
        override val error = Color(0xFFFFABAB)
        override val onError = Color(0xFF2A0000)
        override val errorContainer = Color(0xFF450909)
        override val onErrorContainer = Color(0xFFFFD7D7)

        // --- Outlines. Both `outline` and `outlineVariant` clear 3:1 against surfaces.
        override val outline = Color(0xFFD0D0D0)
        override val outlineVariant = Color(0xFF767676)
        override val scrim = Color(0x99000000)

        // --- Surface steps Material 3 introduced: the ones that let a card sit on a page without a shadow.
        override val surfaceBright = Color(0xFF262626)
        override val surfaceDim = Color(0xFF000000)
        override val surfaceContainer = Color(0xFF101010)
        override val surfaceContainerHigh = Color(0xFF181818)
        override val surfaceContainerHighest = Color(0xFF202020)
        override val surfaceContainerLow = Color(0xFF000000)
        override val surfaceContainerLowest = Color(0xFF000000)

        // --- Roles Material has no name for. Still design tokens, still measured.
        override val ok = Color(0xFF9CF0B4)
        override val onOk = Color(0xFF00210C)
        override val okContainer = Color(0xFF10331A)
        override val onOkContainer = Color(0xFFCFF7D8)
        override val focus = Color(0xFFA8F2D6)
    }
}
