package com.jeffers.phonediary.security

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager

/**
 * The two window defences every screen that shows a credential or a pairing secret needs.
 *
 * **Tapjacking.** An overlay window drawn by another app can sit on top of ours and pass
 * touches through, so a tap the child thinks lands on "Close" lands on something else
 * entirely. `filterTouchesWhenObscured` makes the framework drop any touch that arrives
 * while our window is obscured — on the decor view that covers the whole content tree,
 * because dispatch returns before reaching children.
 *
 * **Overlay windows.** `setHideOverlayWindows(true)` (API 31+, and this app's floor is 31)
 * asks the window manager to hide non-system overlays for as long as this window is
 * visible, which is the platform's own defence for exactly the screens that carry a code,
 * a QR to be enrolled, or a consent decision.
 *
 * **Screenshots.** `FLAG_SECURE` is opt-in rather than automatic: a break-glass code and a
 * provisioning QR must not sit in the recents thumbnail or a screenshot folder, but the
 * child's home screen is theirs to screenshot, and a blanket flag would quietly break
 * every support flow that asks a parent to send a picture of what they see.
 */
object SecureWindow {
    /**
     * @param secure true on screens whose contents are secret (codes, QR, consent), false
     *   on screens that only need the tapjacking and overlay defences.
     */
    fun apply(
        activity: Activity,
        secure: Boolean = false,
    ) {
        if (secure) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        activity.window.setHideOverlayWindows(true)
        blockObscuredTouches(activity.window.decorView)
    }

    /**
     * Sets the flag on the decor view and everything already inside it.
     *
     * The decor view alone is enough for a Compose screen (dispatch is filtered before it
     * reaches any child), but an activity that inflates XML or adds a view later gets its
     * own dispatch path, so the walk keeps a nested surface from being the one hole.
     */
    fun blockObscuredTouches(view: View) {
        view.filterTouchesWhenObscured = true
        if (view !is ViewGroup) return
        for (index in 0 until view.childCount) {
            blockObscuredTouches(view.getChildAt(index))
        }
    }
}
