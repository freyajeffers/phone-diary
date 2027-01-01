package com.jeffers.phonediary.screens

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.jeffers.phonediary.ui.TextAction

/**
 * Shared confirmation dialog for returning a paired phone to setup.
 *
 * Re-pairing leaves `device.json` and `InstallId` on disk so recovery can reconnect the same
 * device identity without wiping local diary data, so both Home and Settings show the same
 * non-destructive explanation before calling `onConfirm`.
 */
@Composable
internal fun RePairConfirmationDialog(
    confirmingState: DialogOpenState,
    onConfirm: () -> Unit,
) {
    if (!confirmingState.isOpen) return
    // Drawn outside the page's scroll so it is a dialog and not a card that can be scrolled past.
    AlertDialog(
        onDismissRequest = { confirmingState.dismiss() },
        properties = secureDialogProperties(),
        title = { Text("Pair this phone again?") },
        text = {
            SecureDialogWindow()
            Text(
                "This takes you back to setup so you can enter a new pairing code. " +
                    "Local device data stays on disk while you reconnect.",
            )
        },
        confirmButton = {
            TextAction(label = "Pair again") {
                confirmingState.dismiss()
                onConfirm()
            }
        },
        dismissButton = {
            TextAction(label = "Keep this phone") { confirmingState.dismiss() }
        },
    )
}
