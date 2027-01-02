package com.jeffers.phonediary.screens

// The Diary page: what this phone has recorded, and the child's own copy of it.
//
// It is the page the tab set exists for and the one a notice opens on. Two cards today, both
// moved here verbatim from the single column because both answer the same question from two
// sides: the receipt says what was recorded (never its content), and the copy card lets the
// child take the same file the portal can download.
//
// The rows are read from the phone's own encrypted store, never from the network, so this
// page works on a phone that has not synced in weeks.

import androidx.compose.runtime.Composable
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.ui.SectionHeading

@Composable
internal fun PairedDiaryTab(enrollment: Enrollment) {
    PairedTabPage {
        // What has been recorded: the README's promise, on the one screen a child can look
        // at rather than the parent's portal.
        ChildReceipt(active = !enrollment.placeIsInQuestion())

        // Every row that receipt describes, checked row by row with the arithmetic shown.
        DiaryAuditCard(enrollment)

        // Full synced + archived diary history, grouped day by day.
        DiaryHistoryCard(enrollment)

        // What is recorded, and the child's own copy of it.
        DiaryCopyCard(enrollment)

        // What this phone can prove about itself (W12-02G): its hardware key, the approved
        // build it is running, who has opened its records, and a one-tap proof export.
        SectionHeading("Privacy & Proof")
        ProofAndPrivacyCard(enrollment)
    }
}
