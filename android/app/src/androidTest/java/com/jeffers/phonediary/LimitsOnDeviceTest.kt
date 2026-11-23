package com.jeffers.phonediary

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.data.StoredPolicy
import com.jeffers.phonediary.guard.UsageLedger
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * "Your limits", on a real phone rather than in a helper.
 *
 * The unit tests cover the arithmetic; this covers the thing a helper test cannot: that
 * a paired phone renders the budgets it is actually enforcing, read from the policy file
 * the guard reads and the usage ledger the guard measures against. Before this, a budget
 * existed only as a wall: the child met it the moment an app closed, and never before.
 *
 * The pair is written so the numbers are exact: a 30-minute budget with 10 minutes used
 * must read "20 min left of 30". A wrong label or a wrong subtraction fails here.
 */
@RunWith(AndroidJUnit4::class)
class LimitsOnDeviceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val device: UiDevice get() = UiDevice.getInstance(instrumentation)

    @Before
    fun arrangeAPairedPhoneWithOneLimit() {
        DeviceStore(context).save(
            Enrollment(
                deviceId = "test-device",
                familyId = "test-family",
                familyName = "The Winslow household",
                deviceName = "Test phone",
                keyFingerprint = "fp-test",
                publicKeyPem = "test-key",
                accessToken = "test-token",
                lastSyncAtEpochMillis = System.currentTimeMillis(),
                policyRevision = 1,
            ),
        )

        // The same shape PolicyStore.rules() parses — deliberately not a hand-made map,
        // so a change to the policy format breaks this test rather than the screen.
        PolicyStore(context).save(
            StoredPolicy(
                revision = 1,
                keyId = "test",
                signingKeyPem = "test-key",
                canonical = "{}",
                // The app under test limits itself: always installed, so the row shows a
                // quota rather than the "app was removed" wording, on any device.
                body = """{"rules":{"apps":[{"package":"${context.packageName}","daily_budget_seconds":1800}]}}""",
                appliedAtEpochMillis = System.currentTimeMillis(),
            ),
        )

        val ledger = UsageLedger(context)
        ledger.clear()
        ledger.setAtLeast(context.packageName, 600)
    }

    /**
     * The fixture is a pairing that no server knows about, so leaving it behind would
     * hand the next test (or a person) a phone claiming to belong to a family.
     */
    @After
    fun removeTheFixture() {
        PolicyStore(context).clear()
        UsageLedger(context).clear()
        File(context.noBackupFilesDir, "device.json").delete()
    }

    @Test
    fun theChildSeesTheBudgetBeforeItStopsThem() {
        ActivityScenario.launch(MainActivity::class.java).use {
            val appeared = device.wait(Until.hasObject(By.textContains("Your limits")), 15_000)
            assertTrue("The limits section did not render on a paired phone.", appeared)

            assertTrue(
                "The limit was not stated in a sentence a child can read.",
                device.hasObject(By.textContains("20 of 30 min left today")),
            )

            // Evidence for the review, taken from the screen the child actually sees.
            runCatching {
                device.takeScreenshot(
                    File(context.getExternalFilesDir(null), "limits-on-device.png"),
                )
            }
        }
    }

    /**
     * The other half of the promise: with no policy the section must be absent, not
     * empty. "No app has a daily limit" on a phone that has never received a policy
     * would read as permission the family never gave.
     */
    @Test
    fun withoutAPolicyThereIsNoLimitsSection() {
        PolicyStore(context).clear()

        ActivityScenario.launch(MainActivity::class.java).use {
            device.wait(Until.hasObject(By.textContains("This phone")), 15_000)
            assertFalse(
                "A phone with no policy must not claim it has no limits.",
                device.hasObject(By.textContains("Your limits")),
            )
        }
    }
}
