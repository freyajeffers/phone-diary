package com.jeffers.phonediary.screens

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import com.jeffers.phonediary.PairLinkState
import com.jeffers.phonediary.data.parsePairLinkIntent
import com.jeffers.phonediary.ui.PhoneDiaryTheme
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The link's last mile, at the screen (T28): a valid link must leave the code in the
 * field and say what it will pair with, and an unusable link must put its diagnosis under
 * the field rather than leaving it empty with no explanation.
 *
 * Robolectric renders the real composable (the repository's other Compose runtime tests
 * do the same), so this fails if the screen stops applying the request, drops the refusal,
 * or stops clearing a refusal when a good link replaces a bad one. The field's supporting
 * text is exposed as a content description, which is the accessibility contract the setup
 * screen already promises, so the assertions read that.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class OnboardingPairLinkTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `a valid link prefills the field and says what it will pair with`() {
        val request = parsePairLinkIntent("phonediary://pair?code=abcd-2345")!!
        compose.setContent {
            PhoneDiaryTheme {
                OnboardingScreen(pairLink = request)
            }
        }
        assertLinkMessage("Will pair with ABCD-2345.")
    }

    @Test
    fun `a link with a damaged code shows the diagnosis instead of an empty field`() {
        val request = parsePairLinkIntent("phonediary://pair?code=ABCDO234")!!
        assertNotNull(request.message)
        compose.setContent {
            PhoneDiaryTheme {
                OnboardingScreen(pairLink = request)
            }
        }
        assertLinkMessage(request.message!!)
    }

    @Test
    fun `a link that is not this app's own is refused in words`() {
        val request = parsePairLinkIntent("https://portal.example/join?code=ABCD2345")!!
        assertNull(request.code)
        assertNotNull(request.message)
        compose.setContent {
            PhoneDiaryTheme {
                OnboardingScreen(pairLink = request)
            }
        }
        assertLinkMessage(request.message!!)
    }

    @Test
    fun `a link that arrives while the screen is up replaces the refusal and the field`() {
        // The real wiring: the activity holds a PairLinkState and hands its latest request
        // to the screen. Each link gets a new serial, which is what makes the screen read
        // it again instead of treating it as the state it already has.
        val links = PairLinkState()
        compose.setContent {
            PhoneDiaryTheme {
                OnboardingScreen(pairLink = links.request)
            }
        }

        val refused = links.onLink("phonediary://pair?code=ABCD23")!!
        assertLinkMessage(refused.message!!)

        links.onLink("phonediary://pair?code=abcd-2345")
        compose.waitForIdle()

        assertLinkMessage("Will pair with ABCD-2345.")
        compose.onAllNodesWithContentDescription(refused.message!!).assertCountEquals(0)
    }

    /**
     * The setup screen is a long scroll and the code field sits below its disclosure cards,
     * so the message is looked up in the rendered tree rather than asserted at the top of
     * the screen. What is being verified is that the link reached the field's supporting
     * text, not that it is inside the current viewport.
     */
    private fun assertLinkMessage(message: String) {
        compose.onAllNodesWithContentDescription(message).assertCountEquals(1)
    }
}
