package com.jeffers.phonediary.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/**
 * Rendered Compose UI tests and source contracts for the shared validated field and overlay
 * scaffold primitives in `:core-ui` (`PdValidatedTextField`, `PdValidatedSecureTextField`,
 * `PdOverlayScaffold`, and `TextAction`).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CoreUiInputAndOverlayTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `PdValidatedTextField exposes error semantics when errorText is set and submits on IME Done`() {
        val errorState = mutableStateOf<String?>("Code is invalid.")
        var submitted = 0

        compose.setContent {
            PhoneDiaryTheme {
                PdValidatedTextField(
                    value = "BAD",
                    onValueChange = {},
                    label = "Pairing code",
                    errorText = errorState.value,
                    onSubmit = { submitted++ },
                )
            }
        }

        compose
            .onNode(hasSetTextAction())
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, "Code is invalid."))
            .performImeAction()

        assertEquals("IME Done must invoke onSubmit", 1, submitted)

        errorState.value = null
        compose.waitForIdle()
        compose
            .onNode(hasSetTextAction())
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Error))
    }

    @Test
    fun `PdValidatedSecureTextField exposes error semantics and submits on IME Done`() {
        val errorState = mutableStateOf<String?>("Passphrase is too short.")
        var submitted = 0

        compose.setContent {
            PhoneDiaryTheme {
                val state = rememberTextFieldState(initialText = "abc")
                PdValidatedSecureTextField(
                    state = state,
                    label = "Bundle passphrase",
                    errorText = errorState.value,
                    onSubmit = { submitted++ },
                )
            }
        }

        compose
            .onNode(hasSetTextAction())
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, "Passphrase is too short."))
            .performImeAction()

        assertEquals("IME Done must invoke onSubmit on secure field", 1, submitted)

        errorState.value = null
        compose.waitForIdle()
        compose
            .onNode(hasSetTextAction())
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Error))
    }

    @Test
    fun `PdOverlayScaffold intercepts system Back only while backEnabled is true`() {
        val backEnabled = mutableStateOf(true)
        var backCount = 0

        compose.setContent {
            PhoneDiaryTheme {
                PdOverlayScaffold(
                    onBack = { backCount++ },
                    backEnabled = backEnabled.value,
                ) {
                    Text("Overlay content")
                }
            }
        }

        compose.runOnUiThread {
            compose.activity.onBackPressedDispatcher.onBackPressed()
        }
        compose.waitForIdle()
        assertEquals("BackHandler must fire when backEnabled is true", 1, backCount)

        backEnabled.value = false
        compose.waitForIdle()
        assertFalse(
            "Back callback must be disabled when backEnabled is false",
            compose.activity.onBackPressedDispatcher.hasEnabledCallbacks(),
        )
    }

    @Test
    fun `TextAction forwards enabled state to TextButton`() {
        val enabled = mutableStateOf(false)
        var clicks = 0

        compose.setContent {
            PhoneDiaryTheme {
                TextAction(
                    label = "Load a policy from a file",
                    enabled = enabled.value,
                    onClick = { clicks++ },
                )
            }
        }

        compose.onNodeWithText("Load a policy from a file").assertIsNotEnabled()
        compose.onNodeWithText("Load a policy from a file").performClick()
        assertEquals("Disabled TextAction must ignore clicks", 0, clicks)

        enabled.value = true
        compose.waitForIdle()
        compose.onNodeWithText("Load a policy from a file").assertIsEnabled().performClick()
        assertEquals("Enabled TextAction must invoke onClick", 1, clicks)
    }

    @Test
    fun `audited forms and overlays adopt shared core-ui primitives without hardcoded colors or raw dp`() {
        val validatedSource = codeOnly(mainSource("java/com/jeffers/phonediary/ui/PdValidatedTextField.kt"))
        val overlaySource = codeOnly(mainSource("java/com/jeffers/phonediary/ui/PdOverlayScaffold.kt"))
        assertFalse("no hardcoded Color in PdValidatedTextField", Regex("""\bColor\(""").containsMatchIn(validatedSource))
        assertFalse("no raw dp in PdValidatedTextField", Regex("""\b\d+(?:\.\d+)?\.dp\b""").containsMatchIn(validatedSource))
        assertFalse("no raw dp in PdOverlayScaffold", Regex("""\b\d+(?:\.\d+)?\.dp\b""").containsMatchIn(overlaySource))

        assertTrue(
            "BreakGlassEntry uses PdValidatedTextField and PdOverlayScaffold",
            codeOnly(mainSource("java/com/jeffers/phonediary/guard/BreakGlassEntry.kt")).let {
                it.contains("PdValidatedTextField(") && it.contains("PdOverlayScaffold(")
            },
        )
        assertTrue(
            "OnboardingScreen uses PdValidatedTextField",
            codeOnly(mainSource("java/com/jeffers/phonediary/screens/OnboardingScreen.kt")).contains("PdValidatedTextField("),
        )
        assertTrue(
            "SneakernetSection uses PdValidatedSecureTextField and enabled TextAction",
            codeOnly(mainSource("java/com/jeffers/phonediary/screens/SneakernetSection.kt")).let {
                it.contains("PdValidatedSecureTextField(") && it.contains("enabled = ready")
            },
        )
        assertTrue(
            "TransferBackupFlow uses PdOverlayScaffold and enabled = !busy",
            codeOnly(mainSource("java/com/jeffers/phonediary/screens/TransferBackupFlow.kt")).let {
                it.contains("PdOverlayScaffold(") && it.contains("enabled = !busy")
            },
        )
        assertTrue(
            "QrScanSheet uses PdOverlayScaffold",
            codeOnly(mainSource("java/com/jeffers/phonediary/media/QrScanSheet.kt")).contains("PdOverlayScaffold("),
        )
        assertTrue(
            "BlockActivity uses PdOverlayScaffold",
            codeOnly(mainSource("java/com/jeffers/phonediary/guard/BlockActivity.kt")).contains("PdOverlayScaffold("),
        )
    }
}
