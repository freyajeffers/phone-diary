package com.jeffers.phonediary.guard

import android.graphics.Rect
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.screen.ScreenText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import pd.screen_snapshot.v1.FLAGS
import pd.screen_snapshot.v1.sanitizeText
import java.io.File

/**
 * Verifies that password nodes are skipped before reading text in [AppGuardService.gatherText],
 * omitted in [pd.screen_snapshot.v1.sanitizeText], and aligned with child-facing disclosures.
 */
@RunWith(RobolectricTestRunner::class)
class AppGuardServicePasswordExclusionTest {
    @Test
    fun `gatherText skips nodes with isPassword true and password input types`() {
        val root = AccessibilityNodeInfo()
        val heading =
            AccessibilityNodeInfo().apply {
                text = "Sign in"
            }
        val explicitPassword =
            AccessibilityNodeInfo().apply {
                isPassword = true
                text = "TopSecret123!"
                contentDescription = "Explicit password content"
            }
        val inputTypePassword =
            AccessibilityNodeInfo().apply {
                isPassword = false
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                text = "WebSecret456!"
                contentDescription = "InputType password content"
            }
        val numberPassword =
            AccessibilityNodeInfo().apply {
                isPassword = false
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                text = "987654"
                contentDescription = "PIN content"
            }
        val submitButton =
            AccessibilityNodeInfo().apply {
                text = "Continue"
            }
        shadowOf(root).addChild(heading)
        shadowOf(root).addChild(explicitPassword)
        shadowOf(root).addChild(inputTypePassword)
        shadowOf(root).addChild(numberPassword)
        shadowOf(root).addChild(submitButton)

        val gathered = ScreenText.Gatherer()
        AppGuardService.gatherText(root, 0, gathered)
        val result = ScreenText.normalise(gathered.toString()).text

        assertEquals("Sign in Continue", result)
        assertFalse(result.contains("TopSecret123!"))
        assertFalse(result.contains("Explicit password content"))
        assertFalse(result.contains("WebSecret456!"))
        assertFalse(result.contains("InputType password content"))
        assertFalse(result.contains("987654"))
        assertFalse(result.contains("PIN content"))
    }

    @Test
    fun `sanitizeText drops text contentDescription hint and error on password nodes`() {
        val passwordNode =
            AccessibilityNodeInfo().apply {
                isPassword = true
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                text = "s3cr3t-pass"
                contentDescription = "Password field"
                hintText = "Enter password"
                error = "Invalid password"
                setBoundsInScreen(Rect(10, 20, 210, 80))
            }

        assertNull(sanitizeText(passwordNode.text, 500, passwordNode.inputType, passwordNode.isPassword))
        assertNull(sanitizeText(passwordNode.contentDescription, 160, passwordNode.inputType, passwordNode.isPassword))
        assertNull(sanitizeText(passwordNode.hintText, 160, passwordNode.inputType, passwordNode.isPassword))
        assertNull(sanitizeText(passwordNode.error, 160, passwordNode.inputType, passwordNode.isPassword))
        assertEquals(1 shl 7, FLAGS.PW)
    }

    @Test
    fun `child facing disclosures state password fields are skipped`() {
        val onboarding = mainSource("java/com/jeffers/phonediary/screens/OnboardingScreen.kt")
        assertTrue(onboarding.contains("password fields are skipped"))
        assertFalse(onboarding.contains("including visible password fields"))
        assertFalse(onboarding.contains("recorded unredacted"))

        val consent = mainSource("java/com/jeffers/phonediary/ConsentAccessSection.kt")
        assertTrue(consent.contains("password fields are skipped"))
        assertFalse(consent.contains("including visible password fields"))
        assertFalse(consent.contains("short unredacted text excerpt"))

        val appStringsEn = mainSource("res/values/strings.xml")
        assertTrue(appStringsEn.contains("password fields are skipped"))
        assertFalse(appStringsEn.contains("which may include visible password fields"))
        assertFalse(appStringsEn.contains("unredacted screen text"))

        val appStringsEs = mainSource("res/values-es/strings.xml")
        assertTrue(appStringsEs.contains("se omiten los campos de contraseña"))
        assertFalse(appStringsEs.contains("que pueden incluir campos de contraseña visibles"))
        assertFalse(appStringsEs.contains("texto de pantalla sin redactar"))

        val repoRoot = File(System.getProperty("user.dir")!!).parentFile
        val adminStringsEn = File(repoRoot, "feature-admin/src/main/res/values/strings.xml").readText()
        assertTrue(adminStringsEn.contains("skipped before a single character is read"))
        assertFalse(adminStringsEn.contains("recorded unredacted"))

        val adminStringsEs = File(repoRoot, "feature-admin/src/main/res/values-es/strings.xml").readText()
        assertTrue(adminStringsEs.contains("se omiten antes de leer un solo carácter"))
        assertFalse(adminStringsEs.contains("se guardan sin redactar"))
    }
}
