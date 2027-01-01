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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.jeffers.phonediary.R
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.ui.LocaleTime
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PdSecondaryButton
import kotlinx.coroutines.delay
import com.jeffers.phonediary.ui.R as CoreUiR

@Composable
internal fun ChildReceipt(active: Boolean) {
    val context = LocalContext.current
    val log = remember { CaptureLog.forContext(context) }
    var expanded by remember { mutableStateOf(false) }
    // The list is a file that changes underneath us, and a receipt that only refreshes
    // when tapped shows the state from before the last thing was recorded — a quiet lie.
    // A slow tick costs one small file read every five seconds.
    var tick by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(5_000)
            tick++
        }
    }
    val records = remember(tick, expanded) { log.all() }
    val today = remember(records) { log.today() }
    val title = stringResource(R.string.child_receipt_title)

    PdCard(title = title) {
        if (today.isEmpty()) {
            // "Recording starts when this phone next connects" used to sit here under a
            // header that had just said "Synced just now" — two true sentences that read
            // as a contradiction, and the empty list is the ordinary case, not an error.
            Text(
                stringResource(
                    if (active) {
                        R.string.child_receipt_empty_active
                    } else {
                        R.string.child_receipt_empty_inactive
                    },
                ),
                style = MaterialTheme.typography.bodyMedium,
            )
        } else {
            val todayCounts =
                today.entries.joinToString(" · ") { (word, count) ->
                    "$count ${CaptureLog.phrase(word, count)}"
                }
            val transparencyNote = stringResource(R.string.child_receipt_transparency_note)
            val toggleStateDescription =
                stringResource(
                    if (expanded) CoreUiR.string.pd_state_expanded else CoreUiR.string.pd_state_collapsed,
                )
            Text(
                stringResource(R.string.child_receipt_summary_today, todayCounts),
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                transparencyNote,
                modifier =
                    Modifier.clearAndSetSemantics {
                        contentDescription = transparencyNote
                    },
                style = MaterialTheme.typography.bodySmall,
            )
            PdSecondaryButton(
                label =
                    stringResource(
                        if (expanded) R.string.child_receipt_hide_list else R.string.child_receipt_see_list,
                    ),
                modifier =
                    Modifier.semantics {
                        stateDescription = toggleStateDescription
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
                val visibleRecords = records.take(30)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    visibleRecords.forEachIndexed { index, record ->
                        // The label already says what happened ("Browser", "Approximate
                        // location"), so repeating the category on every row adds noise
                        // without information — the counts above are where categories live.
                        val what = record.label.ifBlank { CaptureLog.word(record.type) }
                        val verb = CaptureLog.verb(record.type)
                        val spoken =
                            "${LocaleTime.short(record.at)}  ${if (verb.isBlank()) what else "$verb $what"}"
                        val rowDescription =
                            stringResource(
                                R.string.child_receipt_item_position,
                                spoken,
                                index + 1,
                                visibleRecords.size,
                            )
                        Text(
                            spoken,
                            modifier =
                                Modifier.clearAndSetSemantics {
                                    // Identical events are valid, but duplicate speakable text
                                    // makes TalkBack's focus order ambiguous. Keep the visible
                                    // receipt unchanged and give each row its stable position.
                                    contentDescription = rowDescription
                                },
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                Text(
                    stringResource(R.string.child_receipt_privacy_note),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}
