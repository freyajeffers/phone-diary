package com.jeffers.phonediary.screens

// The paired phone's home: a strip of pages, and one page drawn at a time.
//
// It was one 909-line column that mixed six unrelated jobs — the status, the limits, the guard,
// the receipt, the name, the copy, the proof card, device management, consent, backup, the
// sneakernet and the licences. Everything was there and nothing was findable, and at 200% type
// it was a page a reader had to scroll through to reach a button they already knew existed.
//
// This file is now the host and nothing else: it owns which page is showing, it takes the page
// a launch intent asked for, and it hands each page its own cards. Each page is a file of its
// own under this package (`PairedHomeTab.kt`, `PairedDiaryTab.kt`, `PairedRecordedTab.kt`,
// `PairedSettingsTab.kt`, `PairedAboutTab.kt`), the strip and the page frame are in
// `PairedTabs.kt`, and `PairedTabsContractTest` holds the set together: every card the old
// screen drew is drawn on exactly one page.
//
// The diary page is the one page that must exist and the one a notice opens on: it is what
// this phone recorded, which is what a notification about the diary is about.

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.ui.PhoneDiarySpacing

/**
 * The screen a paired phone returns to.
 *
 * It exists because the alternative was a lie: the app used to render onboarding forever, so
 * a phone that was reporting to a family looked exactly like one that had never been set up.
 *
 * Five pages, each one a question:
 *
 * - **Home** — what state this phone is in, whether a limit can stop anything, what is left
 *   today, and the one action that sends a pass now;
 * - **Diary** — what has been recorded, and this child's own copy of it;
 * - **Recorded** — what the phone can prove about itself: its key, its build, who read its
 *   records, and a proof export;
 * - **Settings** — the name the family sees, device management, consent, re-pairing, the
 *   backup/transfer flow and the sneakernet;
 * - **About** — the licences the app owes attribution for.
 *
 * @param tabRequest a page a launch intent asked for (a notice tapped in the shade). It is
 *   applied once per request, not once per composition: the request carries a serial so a
 *   rotation cannot drag the reader back to the diary after they moved on.
 */
@Composable
fun PairedScreen(
    enrollment: Enrollment,
    /**
     * Null on a phone the family manages: Device Owner survives the wipe this action
     * performs, so re-pairing there leaves a handset governed by a policy it cannot fetch
     * (R9-AN-01). The caller decides, and a null callback draws no action at all rather
     * than a disabled one — a control that cannot work is worse than a sentence saying why.
     */
    onPairAgain: (() -> Unit)? = null,
    /** The pass wrote a new enrollment; the caller owns the state the header reads. */
    onCheckedIn: (Enrollment) -> Unit = {},
    tabRequest: PairedTabRequest? = null,
    /** Re-opens the guided post-pairing setup wizard from Home or Settings. */
    onResumeSetup: (SetupWizardStep?) -> Unit = {},
) {
    var selected by rememberSaveable { mutableStateOf(PairedTab.Home) }
    // The last request applied, saved with the page: after a rotation the effect runs again,
    // and without this the same request would run again with it.
    var handledRequest by rememberSaveable { mutableStateOf(0L) }
    LaunchedEffect(tabRequest?.serial) {
        val request = tabRequest ?: return@LaunchedEffect
        if (request.serial > handledRequest) {
            handledRequest = request.serial
            selected = request.tab
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        PairedTabStrip(
            selected = selected,
            onSelect = { selected = it },
            modifier =
                Modifier.padding(
                    start = PhoneDiarySpacing.Xl,
                    end = PhoneDiarySpacing.Xl,
                    top = PhoneDiarySpacing.Lg,
                ),
        )
        when (selected) {
            PairedTab.Home -> PairedHomeTab(enrollment, onPairAgain, onCheckedIn, onResumeSetup)
            PairedTab.Diary -> PairedDiaryTab(enrollment)
            PairedTab.Recorded -> PairedRecordedTab(enrollment)
            PairedTab.Settings -> PairedSettingsTab(enrollment, onPairAgain, onResumeSetup)
            PairedTab.About -> PairedAboutTab()
        }
    }
}
