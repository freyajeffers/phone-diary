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

    /**
     * The buffer an accessibility walk fills, one node at a time.
     *
     * An accessibility tree says the same thing twice. A button carries its label in both
     * `text` and `contentDescription`; a list row's container repeats the title its child
     * already published; a screen's root repeats the section heading. Appending all of
     * them spent the 2 KB budget on a sentence the parent then read twice, and made a
     * capture look longer than the screen was.
     *
     * Only a *repeated consecutive* value is dropped. Two people in a group chat can both
     * be called "Mum", and a message that says a word twice is not a duplicate node — so a
     * value is compared against the one appended immediately before it, never against the
     * whole capture.
     */
    class Gatherer(
        private val limit: Int = DEFAULT_LIMIT,
    ) {
        private val out = StringBuilder()
        private var last: String? = null

        /** The walk stops on this rather than walking a tree it would then discard. */
        val isFull: Boolean get() = out.length >= limit

        /** True until a node contributes something: a blank buffer has no capture in it. */
        val isEmpty: Boolean get() = out.length == 0

        /**
         * Appends one value, unless it is blank or the value just appended.
         *
         * Trimming before the comparison is deliberate: the same label arrives padded or
         * with a trailing newline depending on the widget, and two spellings of one label
         * are one label.
         */
        fun append(value: CharSequence?) {
            val text = value?.toString()?.trim().orEmpty()
            if (text.isEmpty() || text == last) return
            last = text
            out.append(text).append(' ')
        }

        override fun toString(): String = out.toString()
    }

    /**
     * Collapses whitespace, then cuts to [limit] characters without splitting a
     * surrogate pair.
     */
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
            Result(cutAt(collapsed, limit), true)
        }
    }

    /**
     * The first [limit] characters of [text] — or one fewer when the last one is the
     * first half of a pair.
     *
     * Emoji, flags and much of the world's writing sit outside the BMP and take two
     * UTF-16 chars. Cutting between them leaves a lone high surrogate: JSON encoders
     * replace it with U+FFFD, and a reader that does not is handed a string that is not
     * valid UTF-16 at all. Losing one character at the boundary is invisible; half an
     * emoji is a corrupt capture.
     */
    fun cutAt(
        text: String,
        limit: Int,
    ): String {
        if (limit <= 0 || text.length <= limit) return text
        val end = if (Character.isHighSurrogate(text[limit - 1])) limit - 1 else limit
        return text.substring(0, end)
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
