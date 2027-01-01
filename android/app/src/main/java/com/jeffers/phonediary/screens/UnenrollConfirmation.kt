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

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.jeffers.phonediary.R
import com.jeffers.phonediary.ui.TextAction

@Composable
internal fun UnenrollConfirmationDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = secureDialogProperties(),
        title = { Text(stringResource(R.string.unenroll_dialog_title)) },
        text = {
            SecureDialogWindow()
            Text(
                stringResource(R.string.unenroll_dialog_body),
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            TextAction(label = stringResource(R.string.unenroll_dialog_confirm)) { onConfirm() }
        },
        dismissButton = {
            TextAction(label = stringResource(R.string.unenroll_dialog_cancel)) { onDismiss() }
        },
    )
}
