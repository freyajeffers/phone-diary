package com.jeffers.phonediary.screens

// The Settings page: consent and access first, then device identity, backup and offline
// transfer, device management, open-source licences, and re-pairing at the bottom.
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
import com.jeffers.phonediary.ui.PrimaryAction
import com.jeffers.phonediary.ui.SectionHeading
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
        // Ongoing consent controls sit at the top so children and parents reach them without
        // scrolling past technical transfer and management sections.
        SectionHeading("Consent & Access")
        ConsentAccessSection(enrollment)

        // What this phone is called.
        SectionHeading("Device")
        DeviceNameCard(enrollment)

        // What is recorded, how to move it before an uninstall, and the sneakernet substitute
        // for days without signal.
        SectionHeading("Backup & Offline Transfer")
        BackupSection()
        SneakernetSection()

        // Device management status and the user-space deterrence offer.
        SectionHeading("Device Management")
        DeviceOwnerStatusScreen()
        // Draws nothing on a managed phone, nothing once accepted, and nothing before a
        // family has published rules.
        UserSpaceAdminSection()

        // Open-source attribution (SQLCipher and third-party licences) remains reachable inside
        // the APK without network access.
        SectionHeading("About & Licences")
        LicenceCard()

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
