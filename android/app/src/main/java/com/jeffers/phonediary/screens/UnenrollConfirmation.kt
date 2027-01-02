package com.jeffers.phonediary.screens

// The question before the phone lets go of itself.
//
// `GuardedUnenrollCard` draws a danger control on a screen a child can reach, and the action
// releases Device Owner — the one thing that cannot be undone from this phone, because a
// parent would have to provision the phone again. A single tap on a card that is also used
// to explain the portal path is not enough consent for that, so the control opens this
// dialog and only its confirm button calls back into the unenroller.
//
// The window is hardened like every other dialog in the app: a dialog is a second window, and
// the activity's defences do not reach it. The confirm action is a text action rather than a
// danger button because the dialog already carries the warning; the two actions stay equal in
// weight so the safe one is not buried.

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.jeffers.phonediary.ui.PdScrollableDialog
import com.jeffers.phonediary.ui.TextAction

@Composable
internal fun UnenrollConfirmationDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    PdScrollableDialog(
        onDismissRequest = onDismiss,
        properties = secureDialogProperties(),
        windowHardening = { SecureDialogWindow() },
        title = { Text("Finish managing this phone?") },
        confirmButton = {
            TextAction(label = "Finish managing") { onConfirm() }
        },
        dismissButton = {
            TextAction(label = "Cancel") { onDismiss() }
        },
        text = {
            Text(
                "This removes the rules, the app blocks and the hidden apps this phone has " +
                    "applied, and releases the phone from management. It cannot be undone from " +
                    "this phone: a parent would have to set it up again.",
                style = MaterialTheme.typography.bodyMedium,
            )
        },
    )
}
