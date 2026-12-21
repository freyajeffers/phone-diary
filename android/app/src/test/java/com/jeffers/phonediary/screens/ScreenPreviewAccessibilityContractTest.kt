package com.jeffers.phonediary.screens

import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.ui.PhoneDiaryPalette
import org.junit.Assert.assertTrue
import org.junit.Test

/** Contracts for the child-owned, content-free screen schematic. */
class ScreenPreviewAccessibilityContractTest {
    private val canvas = mainSource("java/com/jeffers/phonediary/screens/ScreenPreviewCanvas.kt")
    private val model = mainSource("java/com/jeffers/phonediary/screens/ScreenPreviewModel.kt")
    private val screen = mainSource("java/com/jeffers/phonediary/screens/PairedScreen.kt")
    private val accessibility = mainSource("java/com/jeffers/phonediary/ui/OnboardingAccessibility.kt")

    @Test
    fun `schematic exposes role and redacted-area boundary descriptions`() {
        assertTrue(canvas.contains("semantics"))
        assertTrue(canvas.contains("contentDescription = screenPreviewBoundaryDescriptions(document).joinToString"))
        assertTrue(model.contains("Boundary ${'$'}{index + 1}"))
        assertTrue(model.contains("Redacted area ${'$'}{index + 1}"))
        assertTrue(model.contains("redacted media boundary"))
    }

    @Test
    fun `viewer uses kit controls whose touch target floor is at least 48dp`() {
        assertTrue(screen.contains("PdSecondaryButton("))
        assertTrue(screen.contains("TextAction(label = stringResource(R.string.screen_previews_heading)"))
        assertTrue(
            "the shared button kit owns the 48dp floor",
            accessibility.contains("val MinimumTouchTarget: Dp = 48.dp"),
        )
    }

    @Test
    fun `selected snapshot opens a secure full screen viewer`() {
        assertTrue(screen.contains("ScreenPreviewFullScreenBody"))
        assertTrue(screen.contains("usePlatformDefaultWidth = false"))
        assertTrue(screen.contains("Modifier.fillMaxWidth().weight(1f)"))
        assertTrue(screen.contains("Dialog("))
        // The parent's portal offers both views; the child's viewer must not offer less.
        assertTrue(screen.contains("R.string.screen_preview_schematic"))
        assertTrue(screen.contains("R.string.screen_preview_raw_data"))
    }

    @Test
    fun `the raw view is verbatim and never leaves the secure dialog`() {
        val fullScreen = screen.substringAfter("private fun ScreenPreviewFullScreenBody")

        // The verbatim payload and the captured text, exactly as the RPC returned them.
        assertTrue(fullScreen.contains("selected.snapshot.verbatimJson()"))
        assertTrue(fullScreen.contains("selected.screenText"))
        // Both are drawn inside the dialog that SecureDialogWindow secures, not on the
        // PIN-free receipt: the preview body is only reachable from the secure Dialog branch.
        val secureBranch = screen.substringAfter("properties = secureDialogProperties(usePlatformDefaultWidth = false)")
        assertTrue(secureBranch.contains("SecureDialogWindow()"))
        assertTrue(secureBranch.contains("ScreenPreviewFullScreenBody("))
    }

    @Test
    fun `schematic boundary colours meet WCAG non-text AA`() {
        val palette = PhoneDiaryPalette.Light
        assertTrue("outline/surface", contrast(palette.outline, palette.surface) >= 3.0)
        assertTrue("primary/background", contrast(palette.primary, palette.background) >= 3.0)
    }

    @Test
    fun `preview drawing has no inline hardcoded colours`() {
        listOf(canvas, model, screen).forEach { source ->
            assertTrue("Color constructor is palette-owned", !Regex("\\bColor\\(").containsMatchIn(source))
            listOf("Color.White", "Color.Black", "Color.Red", "Color.Green", "Color.Blue").forEach { literal ->
                assertTrue("$literal is forbidden", !source.contains(literal))
            }
        }
    }

    private fun contrast(
        foreground: androidx.compose.ui.graphics.Color,
        background: androidx.compose.ui.graphics.Color,
    ): Double {
        fun channel(value: Float): Double {
            val c = value.toDouble()
            return if (c <= 0.03928) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
        }
        val foregroundLuminance = 0.2126 * channel(foreground.red) + 0.7152 * channel(foreground.green) + 0.0722 * channel(foreground.blue)
        val backgroundLuminance = 0.2126 * channel(background.red) + 0.7152 * channel(background.green) + 0.0722 * channel(background.blue)
        return (maxOf(foregroundLuminance, backgroundLuminance) + 0.05) /
            (minOf(foregroundLuminance, backgroundLuminance) + 0.05)
    }
}
