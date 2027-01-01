package com.jeffers.phonediary.screens

// The About page: the licences the app owes attribution for.
//
// Last on the phone and always present. SQLCipher's Community Edition licence asks for a
// location the user can reach, and a file in a repository is not one; an APK is what a family
// actually receives, so the notice is drawn here rather than only shipped in the checkout.

import androidx.compose.runtime.Composable

@Composable
internal fun PairedAboutTab() {
    PairedTabPage {
        TrustNoticeCard()
        LicenceCard()
    }
}
