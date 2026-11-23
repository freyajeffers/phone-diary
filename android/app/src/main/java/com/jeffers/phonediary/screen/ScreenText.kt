package com.jeffers.phonediary.screen

/**
 * Turns a tree of accessible text into one bounded string.
 *
 * Split out from the traversal so the part that decides *how much* is captured can
 * be tested without a device: the cap is the difference between "a line of context"
 * and "a transcript of someone's afternoon".
 */
object ScreenText {
    /** 2 KB: enough for a message and its sender, not enough for a page of prose. */
    const val DEFAULT_LIMIT = 2_048

    data class Result(
        val text: String,
        val truncated: Boolean,
    ) {
        /** Too short to be worth a row: labels and separators are not content. */
        val isEmpty: Boolean get() = text.count { !it.isWhitespace() } < 8
    }

    fun normalise(
        raw: String,
        limit: Int = DEFAULT_LIMIT,
    ): Result {
        // \s does not match a non-breaking space, and accessibility trees are full
        // of them: a screen made of NBSPs passed the blank check and was stored as
        // an empty capture.
        val collapsed = raw.replace(Regex("[\\s\\u00A0\\u200B\\u200C\\u200D\\uFEFF]+"), " ").trim()
        return if (collapsed.length <= limit) {
            Result(collapsed, false)
        } else {
            Result(collapsed.take(limit), true)
        }
    }

    /**
     * Whether this package is one the family asked us not to read.
     *
     * Checked before traversal rather than after, so a blocked app's text is never
     * assembled in memory, let alone sent.
     */
    fun isBlocked(
        packageName: String,
        blocked: Set<String>,
    ): Boolean = packageName in blocked
}
