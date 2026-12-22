package com.jeffers.phonediary.screens

import androidx.compose.runtime.Composable
import com.jeffers.phonediary.data.QueueQuarantine
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PdStatusBanner

/**
 * Says that the queue is holding rows the server refused.
 *
 * The state this draws is `QUEUE_QUARANTINED`: rows have left the queue for the phone's
 * dead-letter shelf and the queue has not moved a batch since. It is deliberately not a
 * repair action — there is nothing for the child to fix, and the rows are already safe on
 * the phone with a signed receipt queued for the family. What the card owes them is the
 * truth: something was not sent, it was kept rather than deleted, and the family was told.
 *
 * Drawn only when the state is set, like [StorageHealthCard], so a healthy phone shows
 * nothing at all.
 */
@Composable
fun QuarantineHealthCard(health: QueueQuarantine.Health) {
    val copy = QuarantineHealthCopy.forHealth(health) ?: return
    PdStatusBanner(
        tone = PdBadgeTone.Warn,
        title = copy.title,
        sentence = copy.sentence,
    )
}
