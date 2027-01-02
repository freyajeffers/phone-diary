package com.jeffers.phonediary.screens

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.moduleResFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The two onboarding guides, held where they are written.
 *
 * There is no Compose test runtime in this repository, so what can be proven about a screen is
 * its code: the restricted-settings card really draws three numbered steps and offers the one
 * button that reaches App info, and the battery card really names this phone's own
 * manufacturer steps instead of a generic sentence. Both are the kind of contract that quietly
 * degrades — a fourth step added without the number, a button that opens a list screen — and
 * neither would fail a compile.
 */
class GuardGuidanceTest {
    @Test
    fun `the restricted settings guide is the three steps the plan promises`() {
        assertEquals(3, RestrictedSettingsGuide.STEPS.size)
        val guideSource = mainSource(GUIDE)
        val card = functionBody(guideSource, "internal fun RestrictedSettingsGuideCard(")
        assertTrue("the guide is a card, with its own heading", card.contains("PdCard("))
        assertTrue(
            "every step is numbered and resolved from string resources where it is drawn",
            card.contains("STEPS.forEachIndexed") && card.contains("stringResource(stepRes)"),
        )
        assertFalse(
            "the guide must not embed the raw vertical ellipsis glyph that TalkBack reads awkwardly",
            guideSource.contains("⋮") ||
                moduleResFile("app", "values/strings.xml").readText().contains("⋮") ||
                moduleResFile("app", "values-es/strings.xml").readText().contains("⋮"),
        )
        assertTrue(
            "the one action opens App info rather than a settings list",
            card.contains("PdPrimaryButton(") && card.contains("openAppInfo("),
        )
    }

    @Test
    fun `the app info intent names this package`() {
        val source = codeOnly(mainSource(GUIDE))
        assertTrue(
            "App info is per-package; a bare settings screen would make the parent hunt",
            source.contains("Settings.ACTION_APPLICATION_DETAILS_SETTINGS") &&
                source.contains("package:\${context.packageName}"),
        )
    }

    @Test
    fun `the battery card names this manufacturer's steps`() {
        val card = functionBody(mainSource(BATTERY), "internal fun BatteryGuidance(")
        assertTrue(
            "the guidance comes from the catalogue, not a hard-coded sentence",
            card.contains("OemQuirkCatalog.guidance("),
        )
        assertTrue("the steps are drawn", card.contains("guidance.steps"))
        assertTrue("the action asks for the exemption", card.contains("BatteryOptimization.requestIntent("))
    }

    private companion object {
        const val GUIDE = "java/com/jeffers/phonediary/screens/RestrictedSettingsGuide.kt"
        const val BATTERY = "java/com/jeffers/phonediary/screens/BatteryGuidance.kt"
    }
}
