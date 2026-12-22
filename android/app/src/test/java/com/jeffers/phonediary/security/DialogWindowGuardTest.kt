package com.jeffers.phonediary.security

import android.app.Activity
import android.app.Dialog
import android.os.IBinder
import android.view.ContextThemeWrapper
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R12-AN-02: a dialog's window is an application window owned by the activity showing it, and
 * the defences are only trusted once that is true.
 *
 * The test builds real `Dialog`s the way the app (or a mistake in it) would: from an activity,
 * from the application context, and with the flags a theme can add. The assertions are about
 * the layout params the window manager reads, not about the Kotlin call that produced them,
 * so a change in how a dialog is constructed cannot quietly satisfy them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DialogWindowGuardTest {
    private val activity: Activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private val activityToken: IBinder? = activity.window.attributes.token

    /** A dialog on the activity, added so its window has the activity's token. */
    private fun activityDialog(): Dialog =
        Dialog(activity).also {
            it.show()
        }

    @Test
    fun `the activity is found through the theme wrapper a dialog actually gets`() {
        // A dialog's context is not the bare activity: Compose and the platform both wrap it
        // in a ContextThemeWrapper, and a plain `as? Activity` cast finds nothing there.
        val wrapped = ContextThemeWrapper(activity, android.R.style.Theme_Material_Dialog)
        val dialog = Dialog(wrapped).also { it.show() }
        assertTrue("the activity must be found through the wrapper", DialogWindowGuard.isActivityBacked(dialog.window!!))
        assertTrue(activity === DialogWindowGuard.activityOf(wrapped))
        assertEquals(DialogWindowGuard.Verdict.HARDENED, DialogWindowGuard.harden(dialog.window!!, activityToken))
    }

    @Test
    fun `an application context wrapped in a theme wrapper is still refused`() {
        val wrapped =
            ContextThemeWrapper(
                ApplicationProvider.getApplicationContext(),
                android.R.style.Theme_Material_Dialog,
            )
        assertEquals(null, DialogWindowGuard.activityOf(wrapped))
        assertFalse(DialogWindowGuard.isActivityBacked(Dialog(ApplicationProvider.getApplicationContext()).window!!))
    }

    @Test
    fun `a dialog shown from the activity is the activity's application window`() {
        val window = activityDialog().window!!
        assertTrue(DialogWindowGuard.isApplicationWindow(window))
        assertTrue(DialogWindowGuard.activityTokenMatches(window, activityToken))
        assertEquals(DialogWindowGuard.Verdict.HARDENED, DialogWindowGuard.harden(window, activityToken))
    }

    @Test
    fun `a dialog built from the application context is refused`() {
        // The context is the trap: this constructor compiles and, on some versions, even
        // shows. It has no activity behind it, so there is no token to trust.
        val dialog = Dialog(ApplicationProvider.getApplicationContext())
        assertFalse(DialogWindowGuard.activityTokenMatches(dialog.window!!, activityToken))
        assertEquals(DialogWindowGuard.Verdict.NO_ACTIVITY, DialogWindowGuard.harden(dialog.window!!, null))
    }

    @Test
    fun `a dialog whose token is another activity's is refused`() {
        val other: Activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val window = Dialog(other).also { it.show() }.window!!
        assertEquals(DialogWindowGuard.Verdict.FOREIGN_TOKEN, DialogWindowGuard.harden(window, activityToken))
        assertFalse(DialogWindowGuard.activityTokenMatches(window, activityToken))
    }

    @Test
    fun `a dialog with no activity token at all is refused`() {
        val window = activityDialog().window!!
        assertEquals(DialogWindowGuard.Verdict.NO_ACTIVITY, DialogWindowGuard.harden(window, null))
    }

    @Test
    fun `an overlay-typed window is refused rather than relabelled`() {
        val window = activityDialog().window!!
        window.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        assertFalse(DialogWindowGuard.isApplicationWindow(window))
        assertEquals(DialogWindowGuard.Verdict.WRONG_TYPE, DialogWindowGuard.harden(window, activityToken))
    }

    @Test
    fun `the flags that hand touches to another window are cleared`() {
        val window = activityDialog().window!!
        window.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
        )
        assertFalse(DialogWindowGuard.keepsItsTouches(window))
        assertEquals(DialogWindowGuard.Verdict.HARDENED, DialogWindowGuard.harden(window, activityToken))
        assertTrue(DialogWindowGuard.keepsItsTouches(window))
        assertEquals(0, window.attributes.flags and DialogWindowGuard.forbiddenFlags)
    }

    @Test
    fun `hardening keeps the secure flag the dialog properties set`() {
        val window = activityDialog().window!!
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        assertEquals(DialogWindowGuard.Verdict.HARDENED, DialogWindowGuard.harden(window, activityToken))
        assertTrue(window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
    }
}
