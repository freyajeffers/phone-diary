package com.jeffers.phonediary.screens

// The Home page: what state this phone is in, and what is left today.
//
// Four things, in the order a child asks them:
//
// 1. **what state this phone is in** — the banner, with the check-in action under it, because
//    the sentence the banner draws is the sentence that action changes;
// 2. **what is left today** — `LimitsSection`: a sentence, a badge and a bar per app;
// 3. **whether a limit can stop anything yet** — `GuardSection`, which draws nothing at all
//    when the answer is "yes";
// 4. **how this phone is told** — the push note, which is about being nudged, not about being
//    watched.
//
// The storage and quarantine banners are here rather than on a page of their own because they
// are states of the phone, like the status banner, and a state belongs where the phone's state
// is answered. Each draws nothing at all when it is healthy.

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.jeffers.phonediary.GuardSection
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.data.EventStore
import com.jeffers.phonediary.data.SyncProblem
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.db.StorageState
import com.jeffers.phonediary.guard.LimitsSection
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PdStatusBanner
import com.jeffers.phonediary.ui.PrimaryAction

@Composable
internal fun PairedHomeTab(
    enrollment: Enrollment,
    onPairAgain: (() -> Unit)?,
    onCheckedIn: (Enrollment) -> Unit,
) {
    val storageState = DiaryDatabase.state()
    val confirmingState = rememberDialogOpenState()
    val confirming = confirmingState.isOpen
    // The queue's own state, drawn only while it is holding something back: rows the server
    // refused are on the phone's dead-letter shelf and the family has a receipt. A card
    // rather than a line in the receipt list because it is a state, not an event. Read once
    // per composition of this page: the shelf only changes during a sync, and every sync
    // that changes it ends by re-reading the enrollment this screen already recomposes on.
    val quarantineContext = LocalContext.current
    val quarantineHealth =
        remember(quarantineContext) {
            runCatching { EventStore(quarantineContext).quarantineHealth() }.getOrNull()
        }
    // Computed once here and shared: the banner's tone and the push control both turn on
    // whether this phone's place in the family is in question.
    val blocking = enrollment.placeIsInQuestion()
    val problem =
        SyncProblem.effective(
            enrollment.syncProblem,
            enrollment.lastSyncAtEpochMillis,
            enrollment.policyRevision,
        )

    PairedTabPage {
        // What state this phone is in. What the phone says has to match what the server
        // does. It used to be a static promise made from a local file, so a phone whose
        // family was deleted went on claiming it was recording.
        //
        // One strip, three channels: the tone (sage when the phone is set up, brick when its
        // place in the family is in question), the silhouette and glyph that survive a
        // reader who cannot tell those two hues apart, and the sentence SyncProblem already
        // classifies. The title stays the screen's own heading size, because on this screen
        // the banner *is* the h1 a listener navigates by.
        PdStatusBanner(
            tone = if (blocking) PdBadgeTone.Bad else PdBadgeTone.Ok,
            title = if (blocking) "This phone needs setting up again" else "This phone is set up",
            sentence =
                SyncProblem.sentence(
                    problem,
                    enrollment.familyName,
                    enrollment.lastSyncAtEpochMillis,
                    System.currentTimeMillis(),
                ),
            titleStyle = MaterialTheme.typography.headlineSmall,
            action =
                if (blocking && onPairAgain != null) {
                    {
                        PrimaryAction(
                            label = "Pair this phone again",
                            onClick = { confirmingState.show() },
                        )
                    }
                } else {
                    null
                },
        )
        if (storageState == StorageState.CORRUPTED_OR_WIPED) {
            StorageHealthCard(state = storageState, onRepair = onPairAgain)
        }
        if (quarantineHealth != null) QuarantineHealthCard(health = quarantineHealth)
        // The action sits under the sentence it changes. A phone that looks quiet may be
        // merely between windows, and this is the one way its owner can find out.
        SyncNowSection(onEnrollmentChanged = onCheckedIn)
        // How this phone is told, which is not the same question as what it is allowed: the
        // wake-up notices live in their own file, and the rest of this screen is a receipt of
        // the family's rules.
        PairedNoticeCards(canChooseDistributor = !blocking)

        // What is left today, directly under the status sentence: "what am I allowed?" is the
        // first question this screen should answer, and a budget that only appears as a wall
        // is a trap. Shown even when sync is failing, because the guard keeps enforcing the
        // stored policy either way — hiding the rules exactly when the phone is detached
        // would hide what is still happening to the child. The section draws nothing at all
        // if no policy is stored.
        LimitsSection()

        // Whether a limit can stop anything yet. Enforcement runs in the accessibility
        // service, so this is the one card that explains a budget which appears to do
        // nothing; it stops drawing itself the moment the service is on.
        GuardSection()

        // The one sentence the diary page cannot give: this page is where the phone's state
        // is answered, so the pointer to the pages below it lives here.
        Text(
            "What was recorded is on Diary; what this phone can prove is on Recorded; " +
                "its name, consent and backup are on Settings.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    if (confirming && onPairAgain != null) {
        RePairConfirmationDialog(
            confirmingState = confirmingState,
            onConfirm = onPairAgain,
        )
    }
}
