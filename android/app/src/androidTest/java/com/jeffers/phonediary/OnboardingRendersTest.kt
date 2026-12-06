package com.jeffers.phonediary

import android.content.Context
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The setup screen, launched for real.
 *
 * `OnboardingScreen` read `retention_days` with `getString` while the sync worker writes
 * an Int, so the app died on launch — `ClassCastException: Integer cannot be cast to
 * String` — on any phone that had already synced a policy. A unit test on the parser
 * cannot catch that: the crash was in the screen's read, not in the parser it now calls.
 * These two tests launch the activity with each shape and require the screen to appear.
 *
 * The enrollment file is deleted first, because a paired phone does not render this
 * screen at all and the test would pass without exercising it.
 */
@RunWith(AndroidJUnit4::class)
class OnboardingRendersTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext
    private val device: UiDevice get() = UiDevice.getInstance(instrumentation)

    @Before
    fun forgetEnrollment() {
        File(context.noBackupFilesDir, "device.json").delete()
        // The capture preferences are the subject: start from a known shape each time.
        context
            .getSharedPreferences("capture", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun rendersWhenRetentionWasWrittenAsAnInt() {
        context
            .getSharedPreferences("capture", Context.MODE_PRIVATE)
            .edit()
            .putInt("retention_days", 30)
            .commit()

        assertSetupScreenRenders()
    }

    @Test
    fun rendersWhenRetentionWasWrittenAsAString() {
        context
            .getSharedPreferences("capture", Context.MODE_PRIVATE)
            .edit()
            .putString("retention_days", "30")
            .commit()

        assertSetupScreenRenders()
    }

    /**
     * Launches the activity and waits for a control that only exists on the setup
     * screen. `ActivityScenario.launch` rethrows a crash from the main thread, so a
     * regression fails here with the stack trace rather than a confusing timeout.
     */
    private fun assertSetupScreenRenders() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val appeared =
                device.wait(
                    Until.hasObject(By.textContains("Pairing code")),
                    15_000,
                )
            assertTrue(
                "The setup screen did not appear; the activity may have crashed on launch.",
                appeared,
            )
            // The consent box and the code field each drew their label as a separate
            // Text, so both announced nothing: an unnamed "unchecked" box and an
            // unnamed edit field. These two assertions are what stop that returning.
            // The box's name is the sentence beside it, so the wording has to follow
            // the copy: this looked for the old "I understand what this phone shares"
            // long after the label had become an agreement rather than a comprehension
            // test, and would have failed a screen that was announcing the right thing.
            assertTrue(
                "The consent box has no accessible name.",
                device.hasObject(By.descContains("I agree that this phone records")),
            )
            assertTrue(
                "The pairing field has no accessible name.",
                device.hasObject(By.descContains("Pairing code from the parent")),
            )
        }
    }
}
