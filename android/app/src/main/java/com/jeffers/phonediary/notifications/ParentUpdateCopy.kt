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
)
