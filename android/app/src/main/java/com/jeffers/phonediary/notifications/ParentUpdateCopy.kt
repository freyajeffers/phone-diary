package com.jeffers.phonediary.notifications

/**
 * The parent-update words, resolved from `strings.xml`.
 *
 * Passed in rather than looked up, so the part that can be wrong — "3:15 PM" versus
 * "tomorrow at 3:15 PM" — stays a pure function that a unit test can read without an
 * Android runtime. The words themselves live in resources so there is one file, and
 * one test, that owns their tone.
 *
 * Each `*Text` and `*Detail` value is an Android format string: the message builders
 * fill it with the values they already have in hand.
 *
 * [minutes] is the one member that is a function rather than a template, because a count is
 * not substituted into a sentence — a language *selects* a form for it (CLDR: English has
 * one and other, Polish has few and many, Arabic six). Android answers that question from
 * its own plural data through `Resources.getQuantityString`, so the selector has to be
 * resolved where a `Resources` exists. Keeping that resolution beside the string lookups
 * means a language change mid-session cannot leave the words and the count forms in
 * different languages.
 */
data class ParentUpdateCopy(
    val bonusTitle: String,
    val bonusText: String,
    val bonusDetail: String,
    val pauseTitle: String,
    val pauseText: String,
    val pauseDetail: String,
    val resumeTitle: String,
    val resumeText: String,
    val resumeDetail: String,
    /** The words a deadline carries besides the clock time itself. */
    val deadlineTomorrow: String,
    val deadlineDated: String,
    /** A span of minutes in the reader's own plural form. */
    val minutes: (Int) -> String,
)
