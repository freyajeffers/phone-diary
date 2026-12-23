package com.jeffers.phonediary.screens

// The Recorded page: what this phone can prove about what it recorded.
//
// The child's side of the transparency promise, beyond the receipt: the proof and privacy
// card is the phone's own account of its hardware key, the build it is running against the
// version the family pinned, who has opened its records, and a one-tap export of the same
// facts. The receipt itself stays on Diary, where what was recorded is listed.

import androidx.compose.runtime.Composable
import com.jeffers.phonediary.data.Enrollment

@Composable
internal fun PairedRecordedTab(enrollment: Enrollment) {
    PairedTabPage {
        // What this phone can prove about itself (W12-02G): its hardware key, the approved
        // build it is running, who has opened its records, and a one-tap proof export.
        ProofAndPrivacyCard(enrollment)
    }
}
