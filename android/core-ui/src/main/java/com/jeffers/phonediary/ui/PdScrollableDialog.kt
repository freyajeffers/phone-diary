package com.jeffers.phonediary.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.DialogProperties

/**
 * A Material 3 modal dialog whose body always scrolls vertically.
 *
 * At 200% font scale on a 360dp phone, even a short warning sentence can grow tall enough to
 * push confirm and dismiss buttons off-screen if the body does not scroll. Centralizing the
 * scroll container here ensures every dialog keeps its actions reachable without each screen
 * re-implementing scrolling.
 *
 * Window hardening (such as `SecureDialogWindow()` and `secureDialogProperties()` in `:app`)
 * is injected via [windowHardening] and [properties] so `:core-ui` stays independent of `:app`
 * and feature modules. [windowHardening] runs inside the dialog's own `text` slot where
 * `LocalView.current` resolves to the dialog's decor view.
 */
@Composable
fun PdScrollableDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    properties: DialogProperties = DialogProperties(),
    windowHardening: (@Composable () -> Unit)? = null,
    scrollState: ScrollState = rememberScrollState(),
    text: @Composable () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        properties = properties,
        title = title,
        text = {
            windowHardening?.invoke()
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(scrollState),
            ) {
                text()
            }
        },
        confirmButton = confirmButton,
        dismissButton = dismissButton,
    )
}
