package com.jeffers.phonediary.screens

import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.jeffers.phonediary.security.DialogWindowGuard
import com.jeffers.phonediary.security.SecureWindow

/**
 * The window defences a Compose dialog needs, applied where the dialog's own window exists.
 *
 * A dialog is a second window, not part of the activity's decor view, so `SecureWindow.apply`
 * on the activity does not reach it: a tapjacking overlay can sit over a confirm button inside
 * a dialog that the screen behind it has already defended (R10-A4-02, R12-AN-02).
 *
 * [secureDialogProperties] carries the screenshot half — `SecureFlagPolicy.SecureOn` makes the
 * dialog's window `FLAG_SECURE` — and [SecureDialogWindow] does the rest: it checks that the
 * window is this activity's application window, hides non-system overlay windows, and drops
 * touches that arrive while the window is obscured. A window that cannot be brought into line
 * is hidden rather than shown with a defence that silently did not apply.
 *
 * Call it inside the dialog's content, not beside the dialog: `LocalView` there is the
 * dialog's own decor view, which is what [DialogWindowProvider] needs to reach.
 */
@Composable
fun SecureDialogWindow(onSecurityFailure: (() -> Unit)? = null) {
    val view = LocalView.current
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current
    val latestOnSecurityFailure by rememberUpdatedState(onSecurityFailure)
    DisposableEffect(view, lifecycle, context) {
        val window = (view.parent as? DialogWindowProvider)?.window
        if (window != null) {
            // The activity is unwrapped rather than cast: inside a dialog the context is a
            // theme wrapper, and a cast would find nothing exactly where the check matters.
            val activity = DialogWindowGuard.activityOf(context)
            val verdict = DialogWindowGuard.harden(window, activity?.window?.attributes?.token)
            if (verdict == DialogWindowGuard.Verdict.HARDENED) {
                SecureWindow.apply(window)
            } else {
                // Fail closed by dismissing the dialog cleanly so focus returns to the parent
                // screen instead of leaving an invisible modal window trapping input. Fall back
                // to hiding the decor view only if a caller did not supply a dismiss callback.
                window.decorView.post {
                    val dismiss = latestOnSecurityFailure
                    if (dismiss != null) {
                        dismiss()
                    } else {
                        window.decorView.rootView.visibility = View.GONE
                    }
                }
            }
        }
        onDispose { }
    }
}

/**
 * Properties for a dialog that asks a destructive or consent question.
 *
 * `securePolicy = SecureFlagPolicy.SecureOn` is the screenshot half: the dialog's window is
 * `FLAG_SECURE` on every API level the app supports rather than inheriting the activity's
 * choice.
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

/**
 * A dialog flag that survives a rotation but not a trip to the background.
 *
 * Compose state survives a configuration change, but the window it was drawn in does not, and
 * a flag that outlives the composition that set it can re-show a question on a screen it no
 * longer belongs to. The state is saveable (a rotation keeps the question open) and cleared
 * on `ON_STOP` (a backgrounded screen does not re-show it, and a process restored after state
 * loss starts closed).
 */
@Composable
fun rememberDialogOpenState(initiallyOpen: Boolean = false): DialogOpenState {
    val open = rememberSaveable { mutableStateOf(initiallyOpen) }
    val lifecycle = LocalLifecycleOwner.current
    // observe ON_STOP directly, and keep observing: repeatOnLifecycle's block is suspended
    // (not returned from) when the lifecycle falls below STARTED, so a block that ends there
    // never runs its cleanup. A rotation also passes through ON_STOP, which is why the flag
    // is saveable: it is cleared here and restored from the saved bundle.
    DisposableEffect(lifecycle, open) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) open.value = false
            }
        lifecycle.lifecycle.addObserver(observer)
        onDispose { lifecycle.lifecycle.removeObserver(observer) }
    }
    return DialogOpenState(open)
}

/** The flag [rememberDialogOpenState] owns, with the show/dismiss the screens use. */
class DialogOpenState internal constructor(
    private val open: MutableState<Boolean>,
) {
    var isOpen: Boolean
        get() = open.value
        set(value) {
            open.value = value
        }

    fun show() {
        open.value = true
    }

    fun dismiss() {
        open.value = false
    }
}
