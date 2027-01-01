package com.jeffers.phonediary.ui

import android.graphics.Bitmap
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.requestFocus
import com.jeffers.phonediary.screens.PairedTab
import com.jeffers.phonediary.screens.PairedTabStrip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

/**
 * Runtime verification of [PhoneDiaryFocusIndication] installed via [LocalIndication]
 * inside [PhoneDiaryTheme].
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneDiaryFocusIndicationTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi")
    fun `PhoneDiaryTheme provides PhoneDiaryFocusIndication via LocalIndication`() {
        var provided: Any? = null
        compose.setContent {
            PhoneDiaryTheme(PhoneDiaryThemeMode.Light) {
                provided = LocalIndication.current
            }
        }
        compose.waitForIdle()
        assertTrue(
            "LocalIndication inside PhoneDiaryTheme must be PhoneDiaryFocusIndication, was $provided",
            provided is PhoneDiaryFocusIndication,
        )
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi")
    fun `button, filter chip, selectable tab, and toggleable row render focus rings when focused`() {
        val theme = mutableStateOf(PhoneDiaryThemeMode.Light)
        lateinit var inputModeManager: InputModeManager

        compose.setContent {
            inputModeManager = LocalInputModeManager.current
            PhoneDiaryTheme(theme.value) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.background)
                            .padding(PhoneDiarySpacing.Lg),
                    verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Md),
                ) {
                    Button(
                        onClick = {},
                        modifier = Modifier.testTag("primary-button"),
                    ) {
                        Text("Primary")
                    }

                    FilterChip(
                        selected = false,
                        onClick = {},
                        label = { Text("Reason") },
                        modifier = Modifier.testTag("filter-chip"),
                    )

                    Box(
                        modifier =
                            Modifier
                                .testTag("selectable-tab")
                                .background(MaterialTheme.colorScheme.surface)
                                .minimumTouchTarget()
                                .selectable(selected = false, role = Role.Tab, onClick = {})
                                .padding(horizontal = PhoneDiarySpacing.Md, vertical = PhoneDiarySpacing.Sm),
                    ) {
                        Text("Overview", color = MaterialTheme.colorScheme.onSurface)
                    }

                    Box(
                        modifier =
                            Modifier
                                .testTag("toggleable-row")
                                .background(MaterialTheme.colorScheme.surface)
                                .minimumTouchTarget()
                                .toggleable(value = false, role = Role.Checkbox, onValueChange = {})
                                .padding(horizontal = PhoneDiarySpacing.Md, vertical = PhoneDiarySpacing.Sm),
                    ) {
                        Text("Consent row", color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }

        // Before entering keyboard mode, none of the controls draw a focus ring.
        for (mode in PhoneDiaryThemeMode.entries) {
            theme.value = mode
            compose.waitForIdle()

            val focusArgb = phoneDiaryExtendedColors(mode).focus.toArgb()
            val haloArgb = phoneDiaryColorScheme(mode).surface.toArgb()

            val unfocusedButtonHalo = countInnerBorderPixels(capture("primary-button"), haloArgb)
            val unfocusedTabPixels = countMatchingPixels(capture("selectable-tab"), focusArgb)
            val unfocusedChipPixels = countMatchingPixels(capture("filter-chip"), focusArgb)
            assertEquals("${mode.id}: unfocused tab should not draw focus ring", 0, unfocusedTabPixels)
            assertEquals("${mode.id}: unfocused chip should not draw focus ring", 0, unfocusedChipPixels)

            // Exit touch mode into keyboard navigation mode, then focus each control.
            compose.runOnIdle { inputModeManager.requestInputMode(InputMode.Keyboard) }
            compose.waitForIdle()

            // Focus the standard filled Button (primary == focus): verify contrasting inner halo renders.
            compose.onNodeWithTag("primary-button").requestFocus().assertIsFocused()
            compose.waitForIdle()
            val focusedButtonHalo = countInnerBorderPixels(capture("primary-button"), haloArgb)
            assertTrue(
                "${mode.id}: focused filled Button must draw contrasting inner halo (before=$unfocusedButtonHalo, after=$focusedButtonHalo)",
                focusedButtonHalo > unfocusedButtonHalo,
            )

            // Focus the FilterChip: verify 3dp focus ring pixels render in extended.focus.
            compose.onNodeWithTag("filter-chip").requestFocus().assertIsFocused()
            compose.waitForIdle()
            val focusedChipPixels = countMatchingPixels(capture("filter-chip"), focusArgb)
            assertTrue(
                "${mode.id}: focused FilterChip must draw focus ring in extended.focus (got $focusedChipPixels px)",
                focusedChipPixels > 0,
            )

            // Focus the Modifier.selectable tab: verify 3dp focus ring pixels render in extended.focus.
            compose.onNodeWithTag("selectable-tab").requestFocus().assertIsFocused()
            compose.waitForIdle()
            val focusedTabPixels = countMatchingPixels(capture("selectable-tab"), focusArgb)
            assertTrue(
                "${mode.id}: focused selectable tab must draw focus ring in extended.focus (got $focusedTabPixels px)",
                focusedTabPixels > 0,
            )

            // Focus the Modifier.toggleable row: verify 3dp focus ring pixels render in extended.focus.
            compose.onNodeWithTag("toggleable-row").requestFocus().assertIsFocused()
            compose.waitForIdle()
            val focusedTogglePixels = countMatchingPixels(capture("toggleable-row"), focusArgb)
            assertTrue(
                "${mode.id}: focused toggleable row must draw focus ring in extended.focus (got $focusedTogglePixels px)",
                focusedTogglePixels > 0,
            )

            // Previous tab lost focus when focus moved away.
            val blurredTabPixels = countMatchingPixels(capture("selectable-tab"), focusArgb)
            assertEquals(
                "${mode.id}: unfocused tab should clear its focus ring after focus moves",
                0,
                blurredTabPixels,
            )
            // Return to touch mode to clear focus before the next theme iteration.
            compose.runOnIdle { inputModeManager.requestInputMode(InputMode.Touch) }
            compose.waitForIdle()
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi")
    fun `touch press on unfocused button does not leave focus ring drawn`() {
        var clicks = 0
        compose.setContent {
            PhoneDiaryTheme(PhoneDiaryThemeMode.Light) {
                Box(
                    modifier =
                        Modifier
                            .testTag("press-tab")
                            .background(MaterialTheme.colorScheme.surface)
                            .minimumTouchTarget()
                            .selectable(selected = false, role = Role.Tab, onClick = { clicks++ })
                            .padding(horizontal = PhoneDiarySpacing.Md, vertical = PhoneDiarySpacing.Sm),
                ) {
                    Text("Tap me", color = MaterialTheme.colorScheme.onSurface)
                }
            }
        }
        compose.waitForIdle()

        compose.onNodeWithTag("press-tab").performTouchInput {
            down(center)
            advanceEventTime(100L)
            up()
        }
        compose.waitForIdle()

        assertEquals(1, clicks)
        val focusArgb = phoneDiaryExtendedColors(PhoneDiaryThemeMode.Light).focus.toArgb()
        assertEquals(0, countMatchingPixels(capture("press-tab"), focusArgb))
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp-mdpi")
    fun `kit buttons and PairedTabStrip render focus rings under PhoneDiaryTheme`() {
        val theme = mutableStateOf(PhoneDiaryThemeMode.Light)
        lateinit var inputModeManager: InputModeManager

        compose.setContent {
            inputModeManager = LocalInputModeManager.current
            PhoneDiaryTheme(theme.value) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.background)
                            .padding(PhoneDiarySpacing.Lg),
                    verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Md),
                ) {
                    PairedTabStrip(
                        selected = PairedTab.Home,
                        onSelect = {},
                    )
                    PdPrimaryButton(
                        label = "Check in now",
                        modifier = Modifier.testTag("pd-primary"),
                        onClick = {},
                    )
                    PdSecondaryButton(
                        label = "Enable push wake-ups",
                        modifier = Modifier.testTag("pd-secondary"),
                        onClick = {},
                    )
                    PdDangerButton(
                        label = "Export and clear",
                        modifier = Modifier.testTag("pd-danger"),
                        onClick = {},
                    )
                }
            }
        }

        val previewDir = System.getenv("PD_FOCUS_PREVIEW_DIR")
        for (mode in listOf(PhoneDiaryThemeMode.Light, PhoneDiaryThemeMode.Dark)) {
            theme.value = mode
            compose.waitForIdle()
            compose.runOnIdle { inputModeManager.requestInputMode(InputMode.Keyboard) }
            compose.waitForIdle()

            val focusArgb = phoneDiaryExtendedColors(mode).focus.toArgb()
            val haloArgb = phoneDiaryColorScheme(mode).surface.toArgb()

            compose.onNodeWithContentDescription(PairedTab.Home.label).requestFocus().assertIsFocused()
            compose.waitForIdle()
            val tabBitmap =
                compose
                    .onNodeWithContentDescription(PairedTab.Home.label)
                    .captureToImage()
                    .asAndroidBitmap()
            assertTrue(
                "${mode.id}: focused PairedTabStrip tab must draw focus ring",
                countMatchingPixels(tabBitmap, focusArgb) > 0,
            )
            dumpPreview(previewDir, "focus-tab-${mode.id}.png")

            compose.onNodeWithTag("pd-primary").requestFocus().assertIsFocused()
            compose.waitForIdle()
            assertTrue(
                "${mode.id}: focused PdPrimaryButton must draw contrasting inner halo",
                countInnerBorderPixels(capture("pd-primary"), haloArgb) > 0,
            )
            dumpPreview(previewDir, "focus-primary-${mode.id}.png")

            compose.onNodeWithTag("pd-secondary").requestFocus().assertIsFocused()
            compose.waitForIdle()
            assertTrue(
                "${mode.id}: focused PdSecondaryButton must draw focus ring",
                countMatchingPixels(capture("pd-secondary"), focusArgb) > 0,
            )

            compose.onNodeWithTag("pd-danger").requestFocus().assertIsFocused()
            compose.waitForIdle()
            assertTrue(
                "${mode.id}: focused PdDangerButton must draw focus ring",
                countMatchingPixels(capture("pd-danger"), focusArgb) > 0,
            )
        }
    }

    private fun dumpPreview(
        dir: String?,
        name: String,
    ) {
        if (dir.isNullOrBlank()) return
        val file = File(dir, name)
        file.parentFile?.mkdirs()
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
    }

    private fun capture(tag: String): Bitmap = compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap()

    private fun countMatchingPixels(
        bitmap: Bitmap,
        targetArgb: Int,
    ): Int {
        var count = 0
        for (y in 0 until bitmap.height) {
            for (x in 0 until bitmap.width) {
                if (bitmap.getPixel(x, y) == targetArgb) {
                    count++
                }
            }
        }
        return count
    }

    /**
     * Counts pixels matching [targetArgb] within the button's interior horizontal band
     * (excluding corners where the pill shape clips to the parent background).
     */
    private fun countInnerBorderPixels(
        bitmap: Bitmap,
        targetArgb: Int,
    ): Int {
        val xStart = bitmap.width / 4
        val xEnd = (bitmap.width * 3) / 4
        var count = 0
        for (y in 0 until bitmap.height) {
            for (x in xStart until xEnd) {
                if (bitmap.getPixel(x, y) == targetArgb) {
                    count++
                }
            }
        }
        return count
    }
}
