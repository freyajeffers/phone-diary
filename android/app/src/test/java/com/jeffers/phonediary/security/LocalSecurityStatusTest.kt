package com.jeffers.phonediary.security

import android.app.Activity
import android.app.Application
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.db.StorageState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class LocalSecurityStatusTest {
    @Test
    fun `release build with active StrongBox reports StrongBox, SQLCipher, disabled backup, and HTTPS-only`() {
        val status =
            LocalSecurityStatus.evaluate(
                storageState = StorageState.READY,
                hardwareKeyLevel = DeviceKeyVault.SecurityLevel.STRONGBOX,
                allowNonStrongBoxFallback = false,
                backupExcluded = true,
                cleartextPermitted = false,
                allowCleartextOverride = false,
            )

        assertTrue(status.encryptionLine().contains("SQLCipher"))
        assertTrue(status.encryptionLine().contains("secure delete"))
        assertTrue(status.hardwareKeyLine().contains("StrongBox hardware key is active"))
        assertTrue(status.backupLine(includeManualExportGuidance = false).contains("cloud backup and cable device transfer are disabled"))
        assertTrue(status.backupLine(includeManualExportGuidance = true).contains(".pdb"))
        assertTrue(status.transportLine().contains("HTTPS using system certificates only"))
    }

    @Test
    fun `debug build with allowNonStrongBoxFallback never claims StrongBox is active`() {
        val levels =
            listOf(
                DeviceKeyVault.SecurityLevel.STRONGBOX,
                DeviceKeyVault.SecurityLevel.TRUSTED_ENVIRONMENT,
                null,
            )
        levels.forEach { level ->
            val status =
                LocalSecurityStatus.evaluate(
                    storageState = StorageState.READY,
                    hardwareKeyLevel = level,
                    allowNonStrongBoxFallback = true,
                    backupExcluded = true,
                    cleartextPermitted = false,
                    allowCleartextOverride = true,
                )
            val hardwareLine = status.hardwareKeyLine()
            assertFalse(
                "debug build (level=$level) must never claim StrongBox is active: $hardwareLine",
                hardwareLine.contains("StrongBox hardware key is active", ignoreCase = true),
            )
            assertTrue(
                "debug build (level=$level) should note debug fallback: $hardwareLine",
                hardwareLine.contains("debug", ignoreCase = true),
            )
            assertTrue(status.transportLine().contains("debug build allows local developer HTTP"))
        }
    }

    @Test
    fun `corrupted storage reports fail-closed encrypted diary and missing hardware key`() {
        val status =
            LocalSecurityStatus.evaluate(
                storageState = StorageState.CORRUPTED_OR_WIPED,
                hardwareKeyLevel = null,
                allowNonStrongBoxFallback = false,
                backupExcluded = true,
                cleartextPermitted = false,
                allowCleartextOverride = false,
            )

        assertTrue(status.encryptionLine().contains("locked closed"))
        assertTrue(status.hardwareKeyLine().contains("missing or reset"))
    }

    @Test
    fun `route-safe screenshot toggle sets and clears FLAG_SECURE while keeping obscured touch filtering`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(android.Manifest.permission.HIDE_OVERLAY_WINDOWS)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()

        SecureWindow.setScreenshotProtection(activity, blocked = true)
        assertTrue(
            "FLAG_SECURE must be set when blocked=true",
            (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0,
        )
        assertTrue(
            "filterTouchesWhenObscured must remain enabled when blocked=true",
            activity.window.decorView.filterTouchesWhenObscured,
        )

        SecureWindow.setScreenshotProtection(activity, blocked = false)
        assertFalse(
            "FLAG_SECURE must be cleared when blocked=false",
            (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0,
        )
        assertTrue(
            "filterTouchesWhenObscured must remain enabled when blocked=false",
            activity.window.decorView.filterTouchesWhenObscured,
        )

        SecureWindow.setScreenshotProtection(activity, blocked = true)
        assertTrue(
            "FLAG_SECURE must re-enable when returning to a sensitive route",
            (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0,
        )
    }
}
