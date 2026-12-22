package com.jeffers.phonediary.security

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.IBinder
import android.view.Window
import android.view.WindowManager

/**
 * Whether a dialog's window is really ours, and whether it is the kind of window an overlay
 * can sit on top of (R12-AN-02).
 *
 * [SecureWindow] hides other apps' overlays and drops obscured touches, but both assume the
 * window it is applied to belongs to this app and sits above ordinary content. A window whose
 * token is not the activity's, or whose type is a sub-window or an overlay, is a different
 * question: the token is what decides who may draw over it, and an overlay-typed window is
 * already in the class this hardening exists to separate us from.
 *
 * The check reads the window's layout params rather than the `Context` the dialog was built
 * with, because the params are what the window manager enforces. A dialog built with an
 * application context has no activity behind it at all, which is [Verdict.NO_ACTIVITY]; a
 * dialog that kept a dead activity's token is [Verdict.FOREIGN_TOKEN].
 */
object DialogWindowGuard {
    /**
     * The window types a dialog that expects to be defended may use.
     *
     * `TYPE_APPLICATION` is what an `AlertDialog` or a Compose `Dialog` gets, and
     * `TYPE_APPLICATION_ATTACHED_DIALOG` is a dialog attached to an existing window. Overlay
     * and sub-window types are excluded on purpose: an overlay is exactly the window class
     * this hardening exists to separate us from, and a sub-window inherits its parent's
     * placement instead of its activity's.
     */
    private val allowedTypes =
        setOf(
            WindowManager.LayoutParams.TYPE_APPLICATION,
            WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG,
        )

    /**
     * The flags a defended dialog must not carry.
     *
     * Each one weakens who receives a touch. `FLAG_NOT_TOUCH_MODAL` lets the window behind
     * take the touches that land outside this one, `FLAG_NOT_FOCUSABLE` (which implies it)
     * does the same for the whole window, `FLAG_NOT_TOUCHABLE` passes every touch through,
     * and `FLAG_WATCH_OUTSIDE_TOUCH` exists to observe touches meant for another window.
     * Together with an overlay on top, any of them is the arrangement a tapjacking attack
     * wants.
     */
    val forbiddenFlags =
        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH

    /**
     * True when [window] may belong to the activity identified by [activityToken].
     *
     * Two pieces of evidence, because either alone has a hole. The window's own `Context`,
     * unwrapped through any [android.content.ContextWrapper], must be an [Activity]: a dialog
     * built from an application context has no activity behind it at all, and the platform
     * would reject it with a `BadTokenException` anyway, so it must never be trusted to reach
     * a screen. The token, when the window has been added and carries one, must be that same
     * activity's: a window that kept a dead activity's token is the leak this refuses. An
     * unadded window has no token yet (the platform assigns one from the activity that shows
     * it), which is why the context check carries that case.
     */
    fun activityTokenMatches(
        window: Window,
        activityToken: IBinder?,
    ): Boolean {
        if (!isActivityBacked(window)) return false
        if (activityToken == null) return false
        val token = window.attributes?.token ?: return true
        return token === activityToken
    }

    /** True when the context [window] was created with unwraps to an [Activity]. */
    fun isActivityBacked(window: Window): Boolean = activityOf(window.context) != null

    /**
     * The activity [context] belongs to, unwrapping theme and other context wrappers.
     *
     * A dialog's context is rarely the bare activity: Compose wraps it in a
     * `ContextThemeWrapper`, and a cast to `Activity` would fail exactly where this check
     * matters most. Null means the context has no activity behind it at all (an application
     * context), which no dialog may be built from.
     */
    fun activityOf(context: Context): Activity? {
        var current: Context = context
        while (current is ContextWrapper) {
            if (current is Activity) return current
            current = current.baseContext
        }
        return current as? Activity
    }

    /** True when [window] is an application window rather than an overlay or a sub-window. */
    fun isApplicationWindow(window: Window): Boolean = window.attributes?.type in allowedTypes

    /** True when no flag in [forbiddenFlags] is set: the window keeps its own touches. */
    fun keepsItsTouches(window: Window): Boolean = (window.attributes?.flags ?: 0) and forbiddenFlags == 0

    /**
     * Checks [window] against the activity it is shown from, and clears the flags that would
     * hand its touches to another window.
     *
     * The flags are cleared through [Window.clearFlags] so the change reaches the window
     * manager when the window is already shown, rather than only editing a copy of the
     * params. The type is checked and not rewritten: a window that is already an overlay
     * cannot be turned into an application window after it has been added, so it is refused
     * instead of being trusted to the assignment.
     *
     * Only [Verdict.HARDENED] is safe to show; every other verdict must dismiss the dialog.
     */
    fun harden(
        window: Window,
        activityToken: IBinder?,
    ): Verdict {
        if (!activityTokenMatches(window, activityToken)) {
            return if (activityToken == null) Verdict.NO_ACTIVITY else Verdict.FOREIGN_TOKEN
        }
        if (!isApplicationWindow(window)) return Verdict.WRONG_TYPE
        window.clearFlags(forbiddenFlags)
        return if (keepsItsTouches(window)) Verdict.HARDENED else Verdict.WEAK_FLAGS
    }

    /** What [harden] could make of a window. Only [HARDENED] is safe to show. */
    enum class Verdict {
        /** The token is the activity's, the type is an application's, no weak flag remains. */
        HARDENED,

        /** There is no activity behind the dialog: an application-context window. */
        NO_ACTIVITY,

        /** The window belongs to another context, or to an activity that is gone. */
        FOREIGN_TOKEN,

        /** The window is an overlay or a sub-window, not an application window. */
        WRONG_TYPE,

        /** A not-touchable / not-focusable / outside-touch flag survived clearing. */
        WEAK_FLAGS,
    }
}
