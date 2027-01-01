package com.jeffers.phonediary.screens

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.guard.BreakGlassEntry
import com.jeffers.phonediary.guard.BreakGlassFooter
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.ui.PhoneDiaryTheme
import com.jeffers.phonediary.ui.TextAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.GraphicsMode

/**
 * Behavioral and structural accessibility tests for enabled states, error semantics,
 * keyboard submission, back handlers, and secure dialog dismissal.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AccessibilityControlsContractTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Before
    fun grantOverlayPermission() {
        val application = ApplicationProvider.getApplicationContext<android.app.Application>()
        Shadows.shadowOf(application).grantPermissions(android.Manifest.permission.HIDE_OVERLAY_WINDOWS)
    }

    @Test
    fun `TextAction forwards enabled state to button semantics`() {
        var clicks = 0
        compose.setContent {
            PhoneDiaryTheme {
                TextAction(label = "Disabled action", enabled = false, onClick = { clicks++ })
                TextAction(label = "Enabled action", enabled = true, onClick = { clicks++ })
            }
        }

        compose.onNodeWithText("Disabled action").assertIsNotEnabled()
        compose.onNodeWithText("Enabled action").assertIsEnabled().performClick()
        assertEquals(1, clicks)
    }

    @Test
    fun `SneakernetSection disables policy load until passphrase is ready and reports short passphrase error`() {
        compose.setContent {
            PhoneDiaryTheme {
                SneakernetSection()
            }
        }

        compose.onNodeWithText("Load a policy from a file").assertIsNotEnabled()

        val field = compose.onNodeWithText("Bundle passphrase")
        field.performTextInput("short")
        field.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Error))
        compose.onNodeWithText("Load a policy from a file").assertIsNotEnabled()

        field.performTextInput("longenoughpassphrase")
        field.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Error))
        compose.onNodeWithText("Load a policy from a file").assertIsEnabled()
    }

    @Test
    fun `RestoreGateSection disables scan action while busy`() {
        compose.setContent {
            PhoneDiaryTheme {
                RestoreGateSection(
                    code = "",
                    onCodeChange = {},
                    keepExisting = false,
                    onKeepExistingChange = {},
                    busy = true,
                )
            }
        }

        compose.onNodeWithText("Scan the code instead").assertIsNotEnabled()
    }

    @Test
    fun `TransferScreen routes system Back to onBack`() {
        var backed = 0
        compose.setContent {
            PhoneDiaryTheme {
                TransferScreen(onBack = { backed++ })
            }
        }

        compose.activityRule.scenario.onActivity { activity ->
            activity.onBackPressedDispatcher.onBackPressed()
        }
        compose.waitForIdle()
        assertEquals(1, backed)
    }

    @Test
    fun `BreakGlassFooter exposes error semantics, submits on IME Done, and collapses on Back`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val entry = BreakGlassEntry(compose.activity, scope) {}
        var redeemed = 0

        compose.setContent {
            PhoneDiaryTheme {
                BreakGlassFooter(entry = entry, onRedeem = { redeemed++ })
            }
        }

        val openLabel = compose.activity.getString(com.jeffers.phonediary.ui.R.string.break_glass_open)
        val hintLabel = compose.activity.getString(com.jeffers.phonediary.ui.R.string.break_glass_hint)

        compose.onNodeWithText(openLabel).performClick()
        val field = compose.onNodeWithText(hintLabel)
        field.assertIsDisplayed()

        // Short code triggers error state and error semantics on the field.
        entry.onCodeChange("1234")
        entry.redeem("com.example.app")
        compose.waitForIdle()
        field.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Error))

        // Full 8-digit code clears error and submits via IME Done.
        field.performTextInput("5678")
        compose.waitForIdle()
        field.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Error))
        field.performImeAction()
        compose.waitForIdle()
        assertEquals(1, redeemed)

        // System Back collapses the open footer.
        compose.activityRule.scenario.onActivity { activity ->
            activity.onBackPressedDispatcher.onBackPressed()
        }
        compose.waitForIdle()
        compose.onNodeWithText(openLabel).assertIsDisplayed()
    }

    @Test
    fun `QrScanSheet, OnboardingScreen, BlockActivity, and SecureDialogs keep required accessibility wiring`() {
        val qrSheet = codeOnly(mainSource("java/com/jeffers/phonediary/media/QrScanSheet.kt"))
        assertTrue("QrScanSheet must handle system Back", qrSheet.contains("BackHandler(onBack = onDismiss)"))
        assertTrue(
            "QrScanSheet must place SecureDialogWindow inside the AlertDialog text slot",
            qrSheet.contains("text = {\n                SecureDialogWindow(onSecurityFailure = onDismiss)"),
        )

        val onboardingSource = codeOnly(mainSource("java/com/jeffers/phonediary/screens/OnboardingScreen.kt"))
        val onboarding = functionBody(onboardingSource, "fun OnboardingScreen(")
        assertTrue("OnboardingScreen must attach error semantics", onboarding.contains("error(codeSupportingText)"))
        assertTrue(
            "OnboardingScreen must wire KeyboardActions onDone",
            onboarding.contains("KeyboardActions(") && onboarding.contains("onDone ="),
        )

        val blockActivity = codeOnly(mainSource("java/com/jeffers/phonediary/guard/BlockActivity.kt"))
        assertTrue("BlockActivity must route system Back to goHome()", blockActivity.contains("handleOnBackPressed() = goHome()"))

        val secureDialogs = codeOnly(mainSource("java/com/jeffers/phonediary/screens/SecureDialogs.kt"))
        assertTrue(
            "SecureDialogWindow must accept onSecurityFailure callback",
            secureDialogs.contains("onSecurityFailure: (() -> Unit)? = null"),
        )
    }
}
