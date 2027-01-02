package com.jeffers.phonediary.screens

// The Settings page: everything about this phone rather than about the diary in it.
//
// The order is the order the single column had, because it was already the order a person
// needs them in: the name the family sees, the backup/transfer flow (the thing to do before
// an uninstall), the sneakernet for the days there is no network, then the management and
// consent surfaces, and the way out of a phone whose setup lapsed at the very bottom.
//
// The re-pair action stays available here for deliberate identity changes, and also surfaces
// inline on Home when this phone's place in the family is in question so recovery is never a
// dead end.

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.jeffers.phonediary.ConsentAccessSection
import com.jeffers.phonediary.admin.DeviceOwnerPairing
import com.jeffers.phonediary.data.Enrollment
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
        RePairConfirmationDialog(
            confirmingState = confirmingState,
            onConfirm = rePair,
        )
    }
}
