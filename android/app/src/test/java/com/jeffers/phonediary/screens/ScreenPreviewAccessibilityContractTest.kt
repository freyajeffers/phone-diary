package com.jeffers.phonediary.screens

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.pairedHomeSource
import com.jeffers.phonediary.ui.PhoneDiaryPalette
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/** Source-level accessibility contracts for the screen snapshot preview viewer. */
class ScreenPreviewAccessibilityContractTest {
    private val canvas = mainSource("java/com/jeffers/phonediary/screens/ScreenPreviewCanvas.kt")
    private val drawing = mainSource("java/com/jeffers/phonediary/screens/ScreenPreviewCanvasDrawing.kt")
    private val model = mainSource("java/com/jeffers/phonediary/screens/ScreenPreviewModel.kt")
    private val diaryCopy = mainSource("java/com/jeffers/phonediary/screens/DiaryCopyCard.kt")
    private val screen = pairedHomeSource()
    private val buttonKit = mainSource("java/com/jeffers/phonediary/ui/PhoneDiaryComponents.kt")
    private val accessibility = mainSource("java/com/jeffers/phonediary/ui/OnboardingAccessibility.kt")

    @Test
    fun `preview exposes role, unredacted text, and unmapped-area boundary descriptions`() {
        assertTrue("ScreenPreviewCanvas must expose Compose semantics", canvas.contains("semantics"))
        assertTrue(
            "each preview boundary must have its own semantics node",
            canvas.contains("ScreenPreviewSemanticsNode(") &&
                canvas.contains("contentDescription = description"),
        )
        assertTrue("canvas must render unredacted node text in stacking order", drawing.contains("drawText("))
        assertTrue("model must label boundaries", model.contains("Boundary ${'$'}{index + 1}"))
        assertTrue("model must label unmapped areas", model.contains("Unmapped area ${'$'}{index + 1}"))
        assertTrue("media boundaries must use non-redacted label", model.contains("\"media boundary\""))
    }

    @Test
    fun `every viewer action delegates to controls with a 48dp minimum target`() {
        assertTrue("viewer back action must be a TextAction", diaryCopy.contains("TextAction("))
        assertTrue(
            "snapshot list must use a shared secondary button",
            diaryCopy.contains("PdSecondaryButton(") && diaryCopy.contains("onClick = { selectedPreview = previews }"),
        )
        assertTrue("viewer must expose the schematic action", diaryCopy.contains("screen_previews_action"))
        assertTrue(
            "TextAction must apply the 48dp height floor",
            accessibility.contains("modifier = modifier.minimumTouchTarget()"),
        )
        assertTrue(
            "PdSecondaryButton must apply the 48dp height floor",
            buttonKit.contains("modifier = modifier.minimumTouchTarget()"),
        )
        assertTrue(
            "the shared minimum touch target must be exactly 48dp",
            accessibility.contains("val MinimumTouchTarget: Dp = 48.dp"),
        )
    }

    @Test
    fun `selected snapshot opens the secure full-screen schematic viewer`() {
        assertTrue("selected snapshot must render ScreenPreviewCanvas", diaryCopy.contains("ScreenPreviewCanvas("))
        assertTrue("viewer must use the sanitized schematic payload", diaryCopy.contains("snapshot = selected.schematic"))
        assertTrue("viewer must fill the available canvas", diaryCopy.contains("modifier = Modifier.fillMaxSize()"))
        assertTrue("viewer dialog must be full width", diaryCopy.contains("usePlatformDefaultWidth = false"))
        assertTrue("viewer dialog must retain the secure window", diaryCopy.contains("SecureDialogWindow()"))
        assertTrue("viewer must use a full-screen surface", diaryCopy.contains("Surface("))
    }

    @Test
    fun `viewer palette roles meet WCAG AA across every supported theme`() {
        val modes =
            listOf(
                "light" to PhoneDiaryPalette.Light,
                "dark" to PhoneDiaryPalette.Dark,
                "oled" to PhoneDiaryPalette.Oled,
                "hc-light" to PhoneDiaryPalette.HcLight,
                "hc-dark" to PhoneDiaryPalette.HcDark,
            )
        modes.forEach { (mode, palette) ->
            val textPairs =
                listOf(
                    "text onSurface/background" to (palette.onSurface to palette.background),
                    "text onSurface/surface" to (palette.onSurface to palette.surface),
                    "text primary/surface" to (palette.primary to palette.surface),
                    "text primary/background" to (palette.primary to palette.background),
                )
            textPairs.forEach { (role, pair) ->
                val ratio = contrast(pair.first, pair.second)
                assertTrue(
                    "$mode: $role measured ${"%.2f".format(ratio)}:1; expected at least 4.5:1",
                    ratio + CONTRAST_EPSILON >= AA_TEXT,
                )
            }
            val graphicalPairs =
                listOf(
                    "canvas outline/background" to (palette.outline to palette.background),
                    "boundary outline/surface" to (palette.outline to palette.surface),
                    "halo tertiary/background" to (palette.tertiary to palette.background),
                    "gap marker outline/surface" to (palette.outline to palette.surface),
                )
            graphicalPairs.forEach { (role, pair) ->
                val ratio = contrast(pair.first, pair.second)
                assertTrue(
                    "$mode: $role measured ${"%.2f".format(ratio)}:1; expected at least 3:1",
                    ratio + CONTRAST_EPSILON >= AA_NON_TEXT,
                )
            }
        }
    }

    @Test
    fun `viewer source has no inline hardcoded color literals`() {
        val viewerFiles =
            listOf(
                "ScreenPreviewCanvas.kt" to canvas,
                "ScreenPreviewModel.kt" to model,
                "DiaryCopyCard.kt" to diaryCopy,
            )
        viewerFiles.forEach { (file, source) ->
            val code = codeOnly(source)
            assertTrue(
                "$file must use PhoneDiaryPalette/MaterialTheme roles, not Color(...) literals",
                !COLOR_CONSTRUCTOR.containsMatchIn(code),
            )
            assertTrue(
                "$file must not use Color named constants",
                !NAMED_COLOR.containsMatchIn(code),
            )
        }
    }

    @Test
    fun `switches draw on surface with outline borders and preview bands carry outline strokes`() {
        val drawingCode = codeOnly(drawing)
        val switchBranch =
            drawingCode.substringAfter("role == \"sw\" ->").substringBefore("role == \"rad\" ->")
        assertTrue(
            "switch track must fill with surface so onSurface labels stay legible",
            switchBranch.contains("drawRoundRect(fill,"),
        )
        assertTrue(
            "switch track must stroke with outline",
            switchBranch.contains("drawRoundRect(outline,") && switchBranch.contains("style = Stroke("),
        )
        assertTrue(
            "switch thumb must draw with primary accent",
            switchBranch.contains("drawCircle(accent,"),
        )

        val canvasCode = codeOnly(canvas)
        val bandBlock = canvasCode.substringAfter("layout.bands.forEach").substringBefore("layout.elements.filter")
        assertTrue(
            "ime and sys preview bands must stroke with colors.outline",
            bandBlock.contains("drawRect(colors.outline,") && bandBlock.contains("style = Stroke("),
        )
    }

    private fun contrast(
        foreground: androidx.compose.ui.graphics.Color,
        background: androidx.compose.ui.graphics.Color,
    ): Double {
        fun channel(value: Float): Double {
            val c = value.toDouble()
            return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        val foregroundLuminance =
            0.2126 * channel(foreground.red) +
                0.7152 * channel(foreground.green) +
                0.0722 * channel(foreground.blue)
        val backgroundLuminance =
            0.2126 * channel(background.red) +
                0.7152 * channel(background.green) +
                0.0722 * channel(background.blue)
        return (maxOf(foregroundLuminance, backgroundLuminance) + 0.05) /
            (minOf(foregroundLuminance, backgroundLuminance) + 0.05)
    }

    private companion object {
        const val AA_TEXT = 4.5
        const val AA_NON_TEXT = 3.0
        const val CONTRAST_EPSILON = 0.000001
        val COLOR_CONSTRUCTOR = Regex("\\bColor\\s*\\(")
        val NAMED_COLOR = Regex("\\bColor\\.(Red|Green|Blue|Black|White|Yellow|Gray|Cyan|Magenta)\\b")
    }
}
