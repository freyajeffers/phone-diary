package com.jeffers.phonediary.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.SecureFlagPolicy
import com.jeffers.phonediary.security.SecureWindow

/**
 * The window defences a Compose dialog needs, applied where the dialog's own window exists.
 *
 * A dialog is a second window, not part of the activity's decor view, so `SecureWindow.apply`
 * on the activity does not reach it: a tapjacking overlay can sit over a confirm button inside
 * a dialog that the screen behind it has already defended (R10-A4-02, R12-AN-02).
 *
 * [secureDialogProperties] carries the screenshot half — `SecureFlagPolicy.SecureOn` makes the
 * dialog's window `FLAG_SECURE` — and [SecureDialogWindow] does the other two: it hides
 * non-system overlay windows and drops touches that arrive while the window is obscured.
 */
@Composable
fun SecureDialogWindow() {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = (view.parent as? DialogWindowProvider)?.window
        if (window != null) {
            SecureWindow.apply(window)
        }
        onDispose { }
    }
}

/**
 * Properties for a dialog that asks a destructive or consent question.
 *
 * `decorFitsSystemWindows = false` is not part of the security story; it is what keeps the
 * dialog's insets aligned with the rest of the app's frame.
 */
fun secureDialogProperties(usePlatformDefaultWidth: Boolean = true): DialogProperties =
    DialogProperties(
        securePolicy = SecureFlagPolicy.SecureOn,
        decorFitsSystemWindows = false,
        usePlatformDefaultWidth = usePlatformDefaultWidth,
    )
