package com.jeffers.phonediary.screens

// The Settings page: everything about this phone rather than about the diary in it.
//
// The order is the order the single column had, because it was already the order a person
// needs them in: the name the family sees, the backup/transfer flow (the thing to do before
// an uninstall), the sneakernet for the days there is no network, then the management and
// consent surfaces, and the way out of a phone whose setup lapsed at the very bottom.
//
// The re-pair action is here and not on Home because it is a settings decision about this
// phone's identity, and because it is destructive: it belongs where a person is deliberately
// changing things, not beside the button they press every day.

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.jeffers.phonediary.ConsentAccessSection
import com.jeffers.phonediary.admin.DeviceOwnerPairing
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.security.LocalSecurityStatus
import com.jeffers.phonediary.ui.PrimaryAction
import com.jeffers.phonediary.ui.TextAction

@Composable
internal fun PairedSettingsTab(
    enrollment: Enrollment,
    onPairAgain: (() -> Unit)?,
) {
    val blocking = enrollment.placeIsInQuestion()
    val rePair = onPairAgain
    val confirmingState = rememberDialogOpenState()
    val confirming = confirmingState.isOpen

    PairedTabPage {
        // What this phone is called.
        DeviceNameCard(enrollment)

        // Live-verified local encryption, hardware key backing, backup exclusion, and HTTPS
        // transport rules — placed beside BackupSection so families know why Android cloud
        // backup and cable transfer will not copy the diary.
        LocalProtectionCard(mode = LocalSecurityStatus.DisplayMode.Settings)

        // What is recorded, and how to move it: the export/clear flow is what to do before an
        // uninstall, and the pair's own card says so.
        BackupSection()

        // The days the phone has no signal at all: the queue leaves as a file, and the
        // family's rules come back as one. It sits after the backup card because it is the
        // narrower tool — a sync substitute, not a way to move to a new phone.
        SneakernetSection()

        // Device management is a status list, consent is a section of consent cards, and the
        // deterrence offer answers the same problem for the other tier: on an ordinary
        // install Android can be made to ask before this app is removed or switched off.
        DeviceOwnerStatusScreen()
        // Draws nothing on a managed phone, nothing once accepted, and nothing before a
        // family has published rules.
        UserSpaceAdminSection()
        ConsentAccessSection(enrollment)

        if (blocking && rePair != null) {
            PrimaryAction(label = "Pair this phone again", onClick = { confirmingState.show() })
        }
        if (rePair == null) {
            Text(DeviceOwnerPairing.MANAGED_SENTENCE)
        } else if (!blocking) {
            TextAction(label = "Pair this phone again") { confirmingState.show() }
        }
    }

    if (confirming && rePair != null) {
        // Without this, a phone whose family was removed or reset keeps a session that fails
        // every call, and the only way out the app offered was uninstalling it — which erases
        // a diary that may not have been exported. The question is drawn outside the page's
        // scroll so it is a dialog and not a card that can be scrolled past.
        AlertDialog(
            onDismissRequest = { confirmingState.dismiss() },
            properties = secureDialogProperties(),
            title = { Text("Pair this phone again?") },
            text = {
                SecureDialogWindow()
                Text(
                    "This forgets what is stored on this phone and takes you back to " +
                        "setup, where you enter a new code. Anything not exported is lost.",
                )
            },
            confirmButton = {
                TextAction(label = "Pair again") {
                    confirmingState.dismiss()
                    rePair()
                }
            },
            dismissButton = {
                TextAction(label = "Keep this phone") { confirmingState.dismiss() }
            },
        )
    }
}
