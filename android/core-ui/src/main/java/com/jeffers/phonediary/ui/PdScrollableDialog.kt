package com.jeffers.phonediary.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.DialogProperties

/**
 * A modal dialog whose body always scrolls vertically at large font scales.
 *
 * At 200% font scale on a 360dp phone, an unscrollable `AlertDialog` body can push its
 * confirm or dismiss actions off the bottom of the dialog window (WCAG 2.2 SC 1.4.4).
 * Wrapping the body slot in a vertical scroll container here ensures every dialog built on
 * top of this primitive keeps its body readable and its action buttons reachable.
 *
 * Window security stays in `:app`: callers pass their `DialogProperties` (such as
 * `secureDialogProperties()`) and invoke their window-hardening composable (such as
 * `SecureDialogWindow()`) through [windowHardening], which runs inside `AlertDialog`'s own
 * composition so `LocalView` resolves to the dialog's `DialogWindowProvider`.
 */
@Composable
fun PdScrollableDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    properties: DialogProperties = DialogProperties(),
    windowHardening: @Composable () -> Unit = {},
    scrollState: ScrollState = rememberScrollState(),
    content: @Composable ColumnScope.() -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        properties = properties,
        title = title,
        text = {
            windowHardening()
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(scrollState),
                verticalArrangement = Arrangement.spacedBy(PhoneDiarySpacing.Sm),
                content = content,
            )
        },
        confirmButton = confirmButton,
        dismissButton = dismissButton,
    )
}
