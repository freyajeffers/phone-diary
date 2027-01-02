package com.jeffers.phonediary.screens

// The Privacy & Consent page: consent permissions and cryptographic proof in one dedicated place.
//
// Putting consent controls and the proof/privacy card together makes trust and access controls
// one tap away instead of burying consent at the bottom of Settings or hiding proof behind an
// ambiguous tab name.

import androidx.compose.runtime.Composable
import com.jeffers.phonediary.ConsentAccessSection
import com.jeffers.phonediary.data.Enrollment

@Composable
internal fun PairedPrivacyConsentTab(enrollment: Enrollment) {
    PairedTabPage {
        ConsentAccessSection(enrollment)
        // What this phone can prove about itself (W12-02G): its hardware key, the approved
        // build it is running, who has opened its records, and a one-tap proof export.
        ProofAndPrivacyCard(enrollment)
    }
}
