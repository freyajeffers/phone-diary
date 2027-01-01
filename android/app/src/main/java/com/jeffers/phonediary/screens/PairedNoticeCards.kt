package com.jeffers.phonediary.screens

import android.app.Activity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.jeffers.phonediary.push.UnifiedPushRegistrar
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PdCalloutBox
import com.jeffers.phonediary.ui.PdSecondaryButton
import com.jeffers.phonediary.ui.PdStatusBadge

/**
 * What a paired phone says about wake-ups, and the one control those notices lead to.
 *
 * Apart from the rest of the paired screen because this is the only part of it that holds
 * state of its own — which distributor the child chose — and because the promise it has to
 * keep is narrow enough to be worth keeping in one place: a wake-up is a nudge to sync, it
 * never carries a diary entry, and the phone keeps checking in on its own when there is no
 * distributor at all. A parent reading the screen should be able to tell that turning this
 * on adds a way to be told, not a way to be watched.
 *
 * [canChooseDistributor] is false while the phone's place in the family is in question: a
 * phone whose setup has lapsed has nothing to register, and offering the button would
 * suggest that fixing push fixes that.
 */
@Composable
fun PairedNoticeCards(canChooseDistributor: Boolean) {
    val context = LocalContext.current
    var chosen by remember { mutableStateOf(UnifiedPushRegistrar.hasSavedDistributor(context)) }
    var announceStatus by remember { mutableStateOf(false) }
    var message by
        remember(chosen) {
            mutableStateOf(
                if (chosen) {
                    "Push wake-ups are configured."
                } else {
                    "Push wake-ups are not configured; polling remains active."
                },
            )
        }

    // A standing explanation, not an answer to anything: it is a callout so it reads as a
    // note rather than as body text that happens to be nearby, and it is not a live region
    // because nothing just happened.
    PdCalloutBox(
        sentence =
            "Optional push wake-ups never contain diary data; this phone still uses periodic " +
                "and foreground sync when push is unavailable.",
        tone = PdBadgeTone.Neutral,
    )
    PdStatusBadge(
        label = message,
        tone = if (chosen) PdBadgeTone.Ok else PdBadgeTone.Neutral,
        announce = announceStatus,
    )
    // Outlined, not filled: a wake-up is optional and *Check in now* is the screen's own
    // verb, so this control must not compete with it for the first press.
    PdSecondaryButton(
        label = if (chosen) "Refresh push registration" else "Enable push wake-ups",
        enabled = canChooseDistributor && context is Activity,
        onClick = {
            val activity = context as? Activity ?: return@PdSecondaryButton
            announceStatus = true
            message = "Selecting a push service…"
            UnifiedPushRegistrar.chooseDistributor(activity) { available ->
                chosen = available
                message =
                    if (available) {
                        "Push wake-ups are configured."
                    } else {
                        "No push service was selected; polling remains active."
                    }
            }
        },
    )
}
