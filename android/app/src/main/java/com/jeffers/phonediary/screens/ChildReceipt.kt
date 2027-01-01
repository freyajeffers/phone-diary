package com.jeffers.phonediary.screens

// "What this phone has recorded" — the child's side of the transparency promise.
//
// Deliberately a receipt, not a copy of the diary: the categories, the times, and the app,
// never the words. A second copy of every notification body on the child's own phone would be
// the opposite of a privacy feature.
//
// It is collapsible because the summary is the answer to the question a child actually asks —
// "is it recording me right now?" — and thirty timestamped lines are the follow-up. The
// disclosure is a real disclosure, not a toggle that lies about its state: the control carries
// a `stateDescription`, and `expand`/`collapse` are attached to it, so TalkBack says
// "collapsed" when it is, and a switch-access user can open the list from the actions menu
// without hunting for the control that happens to be on screen.
//
// Drawn on the Diary page; `PairedDiaryTab` is its only caller.

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.CaptureRecord
import com.jeffers.phonediary.ui.LocaleTime
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PdSecondaryButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
internal fun ChildReceipt(active: Boolean) {
    val context = LocalContext.current
    val log = remember(context) { CaptureLog.forContext(context) }
    var expanded by remember { mutableStateOf(false) }
    // The list is a file that changes underneath us, and a receipt that only refreshes
    // when tapped shows the state from before the last thing was recorded — a quiet lie.
    // A slow tick costs one small database read every five seconds on Dispatchers.IO.
    var records by remember { mutableStateOf<List<CaptureRecord>>(emptyList()) }
    var today by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    LaunchedEffect(log, expanded) {
        while (true) {
            val (nextRecords, nextToday) =
                withContext(Dispatchers.IO) {
                    runCatching { log.all() to log.today() }.getOrDefault(emptyList<CaptureRecord>() to emptyMap())
                }
            records = nextRecords
            today = nextToday
            delay(5_000)
        }
    }

    PdCard(title = "What this phone has recorded") {
        if (today.isEmpty()) {
            // "Recording starts when this phone next connects" used to sit here under a
            // header that had just said "Synced just now" — two true sentences that read
            // as a contradiction, and the empty list is the ordinary case, not an error.
            Text(
                if (active) {
                    "Nothing recorded today yet — this fills in as the phone is used."
                } else {
                    "Recording has not started yet."
                },
                style = MaterialTheme.typography.bodyMedium,
            )
        } else {
            Text(
                today.entries.joinToString(" · ") { (word, count) ->
                    "$count ${CaptureLog.phrase(word, count)}"
                } + " today",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                "Your parent sees the same things. None of it is hidden from you.",
                modifier =
                    Modifier.clearAndSetSemantics {
                        contentDescription = "Your parent sees the same things. None of it is hidden from you."
                    },
                style = MaterialTheme.typography.bodySmall,
            )
            PdSecondaryButton(
                label = if (expanded) "Hide the list" else "See the list",
                modifier =
                    Modifier.semantics {
                        stateDescription = if (expanded) "Expanded" else "Collapsed"
                        // The actions menu is the difference between a list a switch-access
                        // user can open and one they can only stare at.
                        if (expanded) {
                            collapse {
                                expanded = false
                                true
                            }
                        } else {
                            expand {
                                expanded = true
                                true
                            }
                        }
                    },
                onClick = { expanded = !expanded },
            )
            if (expanded) {
                // The reader's own clock format, not "HH:mm": a 24-hour mask is a decision
                // about who reads this app, and the app now ships a language that writes
                // "3:15" where another writes "15:15".
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    records.take(30).forEachIndexed { index, record ->
                        // The label already says what happened ("Browser", "Approximate
                        // location"), so repeating the category on every row adds noise
                        // without information — the counts above are where categories live.
                        val what = record.label.ifBlank { CaptureLog.word(record.type) }
                        val verb = CaptureLog.verb(record.type)
                        val spoken =
                            "${LocaleTime.short(record.at)}  ${if (verb.isBlank()) what else "$verb $what"}"
                        Text(
                            spoken,
                            modifier =
                                Modifier.clearAndSetSemantics {
                                    // Identical events are valid, but duplicate speakable text
                                    // makes TalkBack's focus order ambiguous. Keep the visible
                                    // receipt unchanged and give each row its stable position.
                                    contentDescription = "$spoken, item ${index + 1} of ${records.take(30).size}"
                                },
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                Text(
                    "Words from notifications and screens are kept only if you agreed to them.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}
