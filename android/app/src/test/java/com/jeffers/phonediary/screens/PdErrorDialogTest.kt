package com.jeffers.phonediary.screens

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.data.ApiError
import com.jeffers.phonediary.data.ApiException
import com.jeffers.phonediary.data.ErrorText
import com.jeffers.phonediary.data.RecoveryRefusal
import com.jeffers.phonediary.data.RecoveryRefused
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.ui.PhoneDiaryTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.GraphicsMode

/**
 * The error-surfacing rule of docs/18-error-surfacing.md, in the three forms this
 * repository can hold it.
 *
 * 1. **The decision, as plain Kotlin.** [pairFailure] and [isRetryable] are pure, so the rule
 *    -- a blocking failure is a dialog, Retry only when the sentence says to try again, a
 *    field mistake is never a dialog -- is asserted exactly.
 * 2. **The dialog, rendered for real.** This repository has a Compose runtime now
 *    (`AdaptiveCardWallTest`, the visual matrix), so the sentence is measured on screen, the
 *    live region is read off the semantics tree (the reason TalkBack announces it at all),
 *    and pressing the action is a real click.
 * 3. **Where each screen uses it, read from the source.** A render proves the dialog works;
 *    it cannot prove the pairing screen chose it over a line of red text. That is structure,
 *    and structure is what the source says.
 *
 * What it cannot prove is how TalkBack sounds on a handset. It proves the pieces that make
 * the announcement possible, and the screens that must use them, cannot be dropped without a
 * failing test.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PdErrorDialogTest {
    @get:Rule
    val compose = createComposeRule()

    /**
     * The dialog asks the window manager to hide overlays, which needs the app's
     * HIDE_OVERLAY_WINDOWS grant. On a device it is declared in the manifest; Robolectric
     * starts with no runtime grants, so the test grants it rather than letting
     * `SecureWindow.apply` throw. (The permission is the production defence, not the thing
     * under test here.)
     */
    @Before
    fun grantOverlayPermission() {
        val application = ApplicationProvider.getApplicationContext<android.app.Application>()
        Shadows.shadowOf(application).grantPermissions(android.Manifest.permission.HIDE_OVERLAY_WINDOWS)
    }

    /** A sentence from the real table, never a literal: the dialog must not invent copy. */
    private val sentence = ErrorText.forPairing(ApiException(ApiError.EXPIRED, "EXPIRED"))

    // ----------------------------------------------------------------------- 1. the rule

    @Test
    fun `a blocking failure is a dialog carrying the ErrorText sentence`() {
        val choice = pairFailure(PairState.Failed(sentence), code = "ABCD-EFGH")

        assertNotNull("a failure must produce the dialog", choice)
        assertEquals("the sentence is ErrorText's, unchanged", sentence, choice?.sentence)
        assertEquals("a refused code is not retried with the same code", "OK", choice?.actionLabel)
        assertFalse(choice?.retries ?: true)
    }

    @Test
    fun `a retryable failure offers Retry`() {
        val choice =
            pairFailure(
                PairState.Failed(sentence, retryable = true),
                code = "ABCD-EFGH",
            )

        assertEquals("Retry", choice?.actionLabel)
        assertTrue(choice?.retries ?: false)
    }

    @Test
    fun `a retryable failure with no code to retry has no Retry`() {
        // The button must never offer an attempt that cannot be made.
        assertEquals("OK", pairFailure(PairState.Failed(sentence, retryable = true), code = null)?.actionLabel)
    }

    @Test
    fun `a field mistake and a working state are not dialogs`() {
        // The field's own diagnosis is inline text under the field; only a failure that
        // stops the person is a window.
        assertNull("the code still being typed is inline", pairFailure(PairState.Idle, code = "ABCD"))
        assertNull("an attempt in flight is inline", pairFailure(PairState.Working, code = "ABCD-EFGH"))
        assertNull("a cancel is not a failure", pairFailure(PairState.Cancelled, code = "ABCD-EFGH"))
    }

    @Test
    fun `only a failure the sentence says to retry offers Retry`() {
        assertEquals(true, isRetryable(ApiException(ApiError.RATE_LIMITED, "PT429")))
        assertEquals(true, isRetryable(ApiException(ApiError.UNKNOWN, "unknown")))
        assertEquals(true, isRetryable(java.net.ConnectException("refused")))
        assertEquals(false, isRetryable(ApiException(ApiError.EXPIRED, "PT410")))
        assertEquals(false, isRetryable(ApiException(ApiError.NOT_FOUND, "PT404")))
        assertEquals(false, isRetryable(ApiException(ApiError.FORBIDDEN, "PT403")))
        assertEquals(false, isRetryable(ApiException(ApiError.AUTH_REFRESH_FAILED, "auth")))
        assertEquals(false, isRetryable(ApiException(ApiError.CONFLICT_STATE, "PT409")))
    }

    @Test
    fun `a refused recovery code is never retried with the same code`() {
        // Every recovery refusal names a new code (or a parent's page) as the next step;
        // offering Retry here would present a spent or revoked code again.
        RecoveryRefusal.entries.forEach { refusal ->
            assertEquals(
                "$refusal must not be retried",
                false,
                isRetryable(RecoveryRefused(refusal)),
            )
        }
    }

    // ------------------------------------------------------------------- 2. the rendering

    @Test
    fun `the rendered dialog shows the sentence, announces it, and its action dismisses`() {
        var dismissed = 0
        compose.setContent {
            PhoneDiaryTheme {
                PdErrorDialog(sentence = sentence, onDismiss = { dismissed++ })
            }
        }

        compose
            .onNodeWithText(sentence)
            .assertExists()
            // Assertive, because it arrives in answer to an action and is the reason
            // nothing else happened. Without the live region the sentence is on screen and
            // never spoken: focus lands on the dialog, not on this text.
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Assertive))

        compose.onNodeWithText("OK").performClick()
        assertEquals("the action dismisses", 1, dismissed)
        compose.onNodeWithText("Dismiss").assertDoesNotExist()
    }

    @Test
    fun `a retry action acts instead of dismissing`() {
        var retried = 0
        var dismissed = 0
        compose.setContent {
            PhoneDiaryTheme {
                PdErrorDialog(
                    sentence = sentence,
                    onDismiss = { dismissed++ },
                    actionLabel = "Retry",
                    onAction = { retried++ },
                )
            }
        }

        compose.onNodeWithText("Retry").performClick()
        assertEquals("Retry runs the attempt again", 1, retried)
        assertEquals("and does not also dismiss", 0, dismissed)

        compose.onNodeWithText("Dismiss").performClick()
        assertEquals("Dismiss closes the retryable dialog", 1, dismissed)
        assertEquals("and does not trigger Retry", 1, retried)
    }

    // --------------------------------------------------------------- 3. the four screens

    private val onboarding by lazy { mainSource("java/com/jeffers/phonediary/screens/OnboardingScreen.kt") }

    @Test
    fun `pairing, recovery and re-pair all surface their refusal through the shared dialog`() {
        // One dialog for all three flows: they share the screen and PairState, and a
        // per-flow drawing is how the three habits (a line here, a banner there) came back
        // last time. `pairFailure` is the one decision, and the screen is its only caller.
        val screen = codeOnly(onboarding)
        assertTrue(
            "the setup screen must draw the shared dialog for a failure",
            screen.contains("PdErrorDialog("),
        )
        assertTrue(
            "and decide it through the one rule rather than an inline `is Failed` branch",
            screen.contains("val failure = pairFailure(state,"),
        )
        val message = functionBody(screen, "private fun PairStateMessage(")
        assertFalse(
            "a failure must not also be a line of red text under the button",
            message.contains("PairState.Failed"),
        )
    }

    @Test
    fun `the device settings screen surfaces its failures through the same dialog`() {
        // The rename card lives in its own file since the paired home was split into tabs;
        // the rule is about the card, not about which file it happens to be in.
        val rename = codeOnly(mainSource("java/com/jeffers/phonediary/screens/DeviceNameCard.kt"))
        val sync = codeOnly(mainSource("java/com/jeffers/phonediary/screens/SyncNowSection.kt"))

        assertTrue("a failed rename is blocking", rename.contains("PdErrorDialog("))
        assertTrue("a refused check-in is blocking", sync.contains("PdErrorDialog("))
    }

    @Test
    fun `a field mistake stays inline beside its field`() {
        // The code field's supporting text is where a mistake in the code belongs: the
        // person is still typing, and a dialog would have to be dismissed before the fix.
        val screen = functionBody(codeOnly(onboarding), "fun OnboardingScreen(")
        assertTrue(
            "the field's diagnosis stays under the field",
            screen.contains("supportingText = {") && screen.contains("codeSupportingText"),
        )
        assertTrue(
            "and a refusal from a scan is said there too, not in a dialog",
            screen.contains("onboardingCodeSupportingText(recoveryMode, refusal,"),
        )
    }

    @Test
    fun `the shared dialog is one component, not a per-screen copy`() {
        // The four screens draw it; only PdErrorDialog.kt declares it. A second declaration
        // is exactly the per-screen one-off this card replaced.
        val screens =
            listOf(
                "java/com/jeffers/phonediary/screens/OnboardingScreen.kt",
                "java/com/jeffers/phonediary/screens/DeviceNameCard.kt",
                "java/com/jeffers/phonediary/screens/SyncNowSection.kt",
            )
        screens.forEach { path ->
            assertTrue(
                "$path must use the shared dialog",
                codeOnly(mainSource(path)).contains("PdErrorDialog("),
            )
        }
        val declaring =
            listOf(
                "java/com/jeffers/phonediary/screens/PdErrorDialog.kt",
            ) + screens
        assertEquals(
            "PdErrorDialog is declared in exactly one place",
            listOf("java/com/jeffers/phonediary/screens/PdErrorDialog.kt"),
            declaring.filter { path -> codeOnly(mainSource(path)).contains("fun PdErrorDialog(") },
        )
    }
}
