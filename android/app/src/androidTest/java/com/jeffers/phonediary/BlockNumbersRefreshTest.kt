package com.jeffers.phonediary

import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.jeffers.phonediary.guard.BlockActivity
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The block screen must quote today's figures, not the first block's.
 *
 * `BlockActivity` is `singleInstance`, so a second block reuses the same activity and
 * arrives through `onNewIntent`. Budget and usage were read in `onCreate` into locals, so
 * the reused screen kept quoting the original numbers: on the handset the guard logged
 * `blocking org.lineageos.jelly (used=2641s budget=960s)` while the child read "you have
 * used 1 minute". A number about a child, shown to that child, has to be true.
 *
 * This launches the real activity, then delivers a second block, and requires the text to
 * change. Waiting for it naturally would mean spending a second allowance in real time.
 */
@RunWith(AndroidJUnit4::class)
class BlockNumbersRefreshTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)

    @Test
    fun `a second block replaces the numbers on screen`() {
        val first =
            Intent(instrumentation.targetContext, BlockActivity::class.java).apply {
                putExtra(BlockActivity.EXTRA_PACKAGE, "org.lineageos.jelly")
                putExtra(BlockActivity.EXTRA_BUDGET_SECONDS, 60)
                putExtra(BlockActivity.EXTRA_USED_SECONDS, 60)
            }

        ActivityScenario.launch<BlockActivity>(first).use { scenario ->
            device.wait(Until.hasObject(By.textContains("used 1 minute")), 5_000)
            assertTrue(
                "the first block did not render its figures",
                device.hasObject(By.textContains("used 1 minute")),
            )

            // Delivered exactly as the guard delivers it: a CLEAR_TOP launch into the
            // single-instance activity, which arrives at onNewIntent. Calling the
            // protected method directly would prove less than this does.
            scenario.onActivity { activity ->
                val second =
                    Intent(activity, BlockActivity::class.java).apply {
                        putExtra(BlockActivity.EXTRA_PACKAGE, "org.lineageos.jelly")
                        putExtra(BlockActivity.EXTRA_BUDGET_SECONDS, 960)
                        putExtra(BlockActivity.EXTRA_USED_SECONDS, 2641)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    }
                activity.startActivity(second)
            }

            device.wait(Until.hasObject(By.textContains("used 44 minutes")), 5_000)
            assertTrue(
                "the screen still shows the first block's usage after a re-block",
                device.hasObject(By.textContains("used 44 minutes")),
            )
            assertTrue(
                "the budget sentence did not refresh",
                device.hasObject(By.textContains("was 16 minutes")),
            )
        }
    }
}
