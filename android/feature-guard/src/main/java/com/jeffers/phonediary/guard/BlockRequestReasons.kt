package com.jeffers.phonediary.guard

import com.jeffers.phonediary.ui.R

/**
 * The five quick answers the block screen offers.
 *
 * The child is asked to explain themselves at the worst possible moment: the app has just
 * closed and they want it back. A keyboard there would be a demand for typing under time
 * pressure, so the whole answer is one tap — a chip's label is what the ask carries, and
 * it reads as a sentence in the parent's "They said" column on the family page.
 *
 * The labels are string resources rather than constants because the note is written in the
 * phone's own language: a child reading Spanish taps a Spanish chip, and the parent sees
 * the reason the child actually chose.
 *
 * The order is part of the contract (`BlockRequestReasonsTest` reads it from this file and
 * from `strings.xml`): the three things a child is most often mid-way through, then the
 * two fall-backs.
 */
object BlockRequestReasons {
    /** The chips, in the order they are offered. */
    val presets: List<Int> =
        listOf(
            R.string.block_reason_homework,
            R.string.block_reason_message,
            R.string.block_reason_music,
            R.string.block_reason_reading,
            R.string.block_reason_almost_done,
        )

    /**
     * `time_requests.note` is `length(note) <= 200`. Past it the server refuses the whole
     * request, so the note is trimmed here rather than arriving as a validation failure a
     * child cannot act on.
     */
    const val NOTE_LIMIT = 200

    /**
     * What the parent's "They said" column reads: the tapped label, trimmed and inside the
     * column's budget. `null` when nothing was tapped — an empty note and no note are the
     * same thing to the family page, and a blank string would render as an empty cell.
     */
    fun noteFor(label: String?): String? =
        label
            ?.trim()
            ?.take(NOTE_LIMIT)
            ?.takeIf { it.isNotEmpty() }
}
