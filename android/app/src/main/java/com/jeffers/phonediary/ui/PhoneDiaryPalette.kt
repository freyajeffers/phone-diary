package com.jeffers.phonediary.ui

import androidx.compose.ui.graphics.Color

/**
 * Phone Diary's palette: warm paper, sage, and a warm charcoal night.
 *
 * Every colour literal in this app lives here. A screen names a Material role
 * (`MaterialTheme.colorScheme.onSurfaceVariant`), never a hex value, so the same
 * screen is legible in either scheme and there is exactly one place to change when a
 * mode is added.
 *
 * The values were chosen against measured contrast, not by eye: every text pair the
 * theme test walks is at least 4.5:1 (WCAG 2.2 AA), and the sage fill is measured
 * against the ink it carries rather than assumed. `outline` clears 3:1 so it can draw
 * a border that means something; `outlineVariant` is a hairline and deliberately
 * quieter, which is why only `outline` is asserted.
 *
 * The scheme pair is the foundation W02-19 layers OLED and high-contrast modes onto:
 * those modes are new ColorScheme values built from these same tokens, not a second
 * palette that could drift from this one.
 */
internal object PhoneDiaryPalette {
    // --- Warm paper (light) -------------------------------------------------------

    /** Page background: unbleached paper, not the default sterile white. */
    val Paper = Color(0xFFF7F4EE)

    /** Raised surface on the paper (sheets, the surface the screens sit on). */
    val PaperRaised = Color(0xFFFAF8F5)

    /** Cards and fields: the one genuinely white element, so it reads as lifted. */
    val Card = Color(0xFFFFFFFF)

    /** Primary text. Warm near-black; a pure #000 on paper reads as a hole. */
    val Ink = Color(0xFF1C1B18)

    /** Secondary text: 6.5:1 on the page, 6.8:1 on a card — quieter, still body-readable. */
    val InkMuted = Color(0xFF5C574E)

    /** Dividers. Decorative only: 1.4:1, never the sole carrier of meaning. */
    val Hairline = Color(0xFFDBD4C7)

    /** Outlines that carry meaning (focus, a checked box): 4.1:1 on paper. */
    val Rule = Color(0xFF7C766B)

    // --- Sage (primary) -----------------------------------------------------------

    /** The action colour: 5.8:1 against paper, 6.4:1 behind white text. */
    val Sage = Color(0xFF2B6A58)

    /** Text and icons on a pale sage container. */
    val SageDeep = Color(0xFF14372C)

    /** Pale sage for containers, so a filled control is not a second brand colour. */
    val SagePale = Color(0xFFD5E5DD)

    // --- Warm amber (tertiary) ----------------------------------------------------

    /**
     * The "something is close" accent. Amber rather than red on purpose: a limit
     * approaching is information, and red is reserved for [Error] — a failure.
     */
    val Amber = Color(0xFF8A5A1A)
    val AmberDeep = Color(0xFF3A2505)
    val AmberPale = Color(0xFFF2E2C6)

    // --- Failure ------------------------------------------------------------------

    /** A brick that belongs to the warm family, not a saturated warning red. */
    val Error = Color(0xFF8C2F2F)
    val OnError = Color(0xFFFFFFFF)
    val ErrorPale = Color(0xFFF6DADA)
    val ErrorDeep = Color(0xFF410E0E)

    // --- Warm charcoal (dark) -----------------------------------------------------

    /** Night background: warm charcoal. A neutral or blue-leaning dark reads cold. */
    val Night = Color(0xFF17140F)
    val NightRaised = Color(0xFF1E1A14)
    val NightCard = Color(0xFF262119)

    /** Primary text at night: warm off-white, never #FFFFFF on charcoal. */
    val Moon = Color(0xFFEDE7DC)

    /** Secondary text at night: 7.6:1 on [NightRaised]. */
    val MoonMuted = Color(0xFFB3AB9D)

    val NightHairline = Color(0xFF3A3428)

    /** Outlines that carry meaning at night: 4.7:1 on [NightRaised]. */
    val NightRule = Color(0xFF8C8578)

    /** Sage turned up so it reads as an action on charcoal: 8.5:1. */
    val SageLight = Color(0xFF7FC3AC)

    /** Ink for text sitting on [SageLight]: 8.4:1. */
    val OnSageLight = Color(0xFF0B1F19)

    val SageDeepNight = Color(0xFF2A4C41)
    val SagePaleNight = Color(0xFFB7E3D2)

    val AmberLight = Color(0xFFD8A75C)
    val OnAmberLight = Color(0xFF2A1D06)
    val AmberDeepNight = Color(0xFF5A421B)
    val AmberPaleNight = Color(0xFFF5DFB8)

    // --- Supporting roles ---------------------------------------------------------
    // Long-tail Material roles: a muted sage secondary, the warm container steps, and
    // the inverse surfaces a snackbar draws on. Named here so the scheme builders below
    // contain no literals at all and every value has one home.
    val SageQuiet = Color(0xFF46685C)
    val SageQuietPale = Color(0xFFDEE9E3)
    val OnSageQuietPale = Color(0xFF1B3229)
    val SageQuietLight = Color(0xFFA9C6B8)
    val OnSageQuietLight = Color(0xFF12332A)
    val SageQuietNight = Color(0xFF2B3F37)
    val OnSageQuietNight = Color(0xFFD3E6DD)
    val PaperSunken = Color(0xFFEDE7DC)
    val PaperInverse = Color(0xFF31302B)
    val OnPaperInverse = Color(0xFFF4F0E8)

    val PaperDim = Color(0xFFE6E1D7)
    val PaperBright = Color(0xFFFDFBF7)
    val PaperContainer = Color(0xFFF5F1E9)
    val PaperContainerHigh = Color(0xFFEFEAE1)
    val PaperContainerHighest = Color(0xFFE9E3D8)

    val ErrorLight = Color(0xFFE08585)
    val OnErrorLight = Color(0xFF330A0A)
    val ErrorPaleNight = Color(0xFF5A1F1F)
    val OnErrorPaleNight = Color(0xFFF7D9D9)

    val NightSunken = Color(0xFF3A3428)
    val NightDim = Color(0xFF120F0B)
    val NightBright = Color(0xFF3A342A)
    val NightContainer = Color(0xFF221E17)
    val NightContainerHigh = Color(0xFF2C2720)
    val NightContainerHighest = Color(0xFF363027)
}
