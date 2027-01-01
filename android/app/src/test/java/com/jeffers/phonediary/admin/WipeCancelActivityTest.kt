package com.jeffers.phonediary.admin

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.os.Looper
import android.view.WindowManager
import androidx.work.Configuration
import androidx.work.WorkManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import java.io.File

/**
 * Verifies [WipeCancelActivity] shows a persistent platform [AlertDialog] for every outcome
 * (missing lockscreen PIN refusal, credential failure/cancellation, and cancellation success),
 * keeps FLAG_SECURE active, and calls `finish()` only when the user taps OK (WCAG 2.2 SC 2.2.1).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WipeCancelActivityTest {
    private val appContext: Application = RuntimeEnvironment.getApplication()

    @Before
    fun reset() {
        shadowOf(appContext).grantPermissions(android.Manifest.permission.HIDE_OVERLAY_WINDOWS)
        appContext
            .getSharedPreferences("pd_remote_actions", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        File(appContext.noBackupFilesDir, "remote_action_journal.jsonl").delete()
        val dpm = appContext.getSystemService(DevicePolicyManager::class.java)
        shadowOf(dpm).setDeviceOwner(ComponentName(appContext.packageName, appContext.packageName))
        if (!WorkManager.isInitialized()) {
            WorkManager.initialize(appContext, Configuration.Builder().build())
        }
    }

    @Test
    fun `missing lockscreen PIN shows persistent AlertDialog with FLAG_SECURE and finishes only on OK`() {
        val keyguard = appContext.getSystemService(KeyguardManager::class.java)
        shadowOf(keyguard).setIsDeviceSecure(false)

        val controller = Robolectric.buildActivity(WipeCancelActivity::class.java).setup()
        val activity = controller.get()

        assertFalse("Activity must remain open until user presses OK", activity.isFinishing)
        assertTrue(
            "FLAG_SECURE must stay active while outcome dialog is visible",
            (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0,
        )

        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull("Refusal must show a platform AlertDialog", dialog)
        val shadowDialog = shadowOf(dialog)
        assertEquals(activity.getString(R.string.wipe_cancel_refused_title), shadowDialog.title.toString())
        assertEquals(activity.getString(R.string.wipe_cancel_no_lockscreen), shadowDialog.message.toString())
        assertFalse("Outcome dialog must not be cancelable outside OK", shadowDialog.isCancelable)

        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Activity must finish after user taps OK", activity.isFinishing)
        controller.close()
    }

    @Test
    fun `credential cancellation shows persistent AlertDialog and finishes only on OK`() {
        val keyguard = appContext.getSystemService(KeyguardManager::class.java)
        shadowOf(keyguard).setIsDeviceSecure(true)

        val controller = Robolectric.buildActivity(WipeCancelActivity::class.java).setup()
        val activity = controller.get()

        val onActivityResult =
            WipeCancelActivity::class.java.getDeclaredMethod(
                "onActivityResult",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Intent::class.java,
            )
        onActivityResult.isAccessible = true
        onActivityResult.invoke(activity, 4_104, Activity.RESULT_CANCELED, null)

        assertFalse("Activity must remain open until user presses OK", activity.isFinishing)
        val dialog = ShadowAlertDialog.getLatestAlertDialog() as AlertDialog
        val shadowDialog = shadowOf(dialog)
        assertEquals(activity.getString(R.string.wipe_cancel_not_cancelled_title), shadowDialog.title.toString())
        assertEquals(activity.getString(R.string.wipe_cancel_auth_cancelled), shadowDialog.message.toString())

        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Activity must finish after user taps OK", activity.isFinishing)
        controller.close()
    }

    @Test
    fun `successful wipe cancellation shows persistent AlertDialog and finishes only on OK`() {
        val keyguard = appContext.getSystemService(KeyguardManager::class.java)
        shadowOf(keyguard).setIsDeviceSecure(true)
        val nowMs = System.currentTimeMillis()
        appContext
            .getSharedPreferences("pd_remote_actions", Context.MODE_PRIVATE)
            .edit()
            .putString("pending_wipe_cmd_id", "cmd-wipe")
            .putLong("pending_wipe_at_ms", nowMs + 86_400_000L)
            .putLong("wipe_scheduled_at_ms", nowMs)
            .commit()

        val controller = Robolectric.buildActivity(WipeCancelActivity::class.java).setup()
        val activity = controller.get()

        val onActivityResult =
            WipeCancelActivity::class.java.getDeclaredMethod(
                "onActivityResult",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Intent::class.java,
            )
        onActivityResult.isAccessible = true
        onActivityResult.invoke(activity, 4_104, Activity.RESULT_OK, null)

        assertFalse("Activity must remain open until user presses OK", activity.isFinishing)
        val dialog = ShadowAlertDialog.getLatestAlertDialog() as AlertDialog
        val shadowDialog = shadowOf(dialog)
        assertEquals(activity.getString(R.string.wipe_cancel_success_title), shadowDialog.title.toString())
        assertEquals(activity.getString(R.string.wipe_cancel_success_message), shadowDialog.message.toString())

        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Activity must finish after user taps OK", activity.isFinishing)
        controller.close()
    }
}
