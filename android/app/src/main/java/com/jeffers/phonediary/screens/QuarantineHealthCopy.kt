package com.jeffers.phonediary.screens

import com.jeffers.phonediary.data.QueueQuarantine

/**
 * Plain-language description of what the queue did with rows the server refused.
 *
 * Pure, so the wording for every count is asserted on the JVM rather than read off a
 * screen: the one thing this card must never do is describe a set-aside row as a loss the
 * child cannot check. The row is on the phone; the receipt is in the queue; both are said.
 */
data class QuarantineHealthCopy(
    val title: String,
    val sentence: String,
) {
    companion object {
        fun forHealth(health: QueueQuarantine.Health): QuarantineHealthCopy? {
            if (!health.quarantined || health.letters <= 0) return null
            val letters = if (health.letters == 1) "1 entry" else "${health.letters} entries"
            val repeats =
                if (health.streak > 1) {
                    " This has happened on ${health.streak} check-ins in a row, so the phone is " +
                        "holding more than one thing back."
                } else {
                    ""
                }
            return QuarantineHealthCopy(
                title = "Some of your diary could not be sent",
                sentence =
                    "The family's server would not accept $letters, so this phone kept " +
                        "them here instead of deleting them, and told your family in your " +
                        "diary that it did.$repeats Nothing has been thrown away, and the " +
                        "rest of your diary keeps sending normally.",
            )
        }
    }
}
