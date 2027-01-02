package com.jeffers.phonediary.screens

// The About page: offline Privacy & Security disclosures alongside third-party licences.
//
// Last on the phone and always present. Repository files are unreachable in an installed
// APK, so both the privacy/security/honest-limits notice and the third-party licence
// attribution are drawn here directly from local APK resources.

import androidx.compose.runtime.Composable

@Composable
internal fun PairedAboutTab() {
    PairedTabPage {
        PrivacySecurityCard()
        LicenceCard()
    }
}
