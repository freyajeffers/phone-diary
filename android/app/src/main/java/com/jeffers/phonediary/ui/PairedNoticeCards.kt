package com.jeffers.phonediary.ui

import android.app.Activity
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.jeffers.phonediary.push.UnifiedPushRegistrar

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

    Text(
        "Optional push wake-ups never contain diary data; this phone still uses periodic and " +
            "foreground sync when push is unavailable.",
        style = MaterialTheme.typography.bodyMedium,
    )
    PdStatusBadge(
        label = message,
        tone = if (chosen) PdBadgeTone.Ok else PdBadgeTone.Neutral,
    )
    Button(
        enabled = canChooseDistributor && context is Activity,
        onClick = {
            val activity = context as? Activity ?: return@Button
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
    ) {
        Text(if (chosen) "Refresh push registration" else "Enable push wake-ups")
    }
}
