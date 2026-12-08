package com.jeffers.phonediary.sneakernet

/**
 * Turning a bundle failure into a sentence a person can act on.
 *
 * A file can fail in more ways than a network call, and the platform's own wording is not
 * a sentence anyone can use — "open failed: EACCES", "InvalidTag". Every refusal here is
 * either authored by the app already ([SneakernetFormat.NotBundle],
 * [SneakernetBundle.NotABundle], [SneakernetTransfer.PolicyBundleRefused]) or a file the
 * app could not read, and only the last one needs a sentence invented for it.
 *
 * Pure, so the wording can be tested without a screen.
 */
object SneakernetCopy {
    /** What a bundle action says when it did not work. */
    fun sentenceFor(failure: Throwable): String =
        when (failure) {
            is SneakernetFormat.WrongPassphrase -> "That passphrase does not open this bundle."
            is SneakernetFormat.NotBundle -> failure.message ?: NOT_A_BUNDLE
            is SneakernetBundle.NotABundle -> failure.message ?: NOT_A_BUNDLE
            is SneakernetTransfer.PolicyBundleRefused -> refusalSentence(failure.reason)
            else -> "That file could not be read. It may have been moved or damaged."
        }

    /** Why a verified policy was refused anyway. */
    fun refusalSentence(reason: String): String =
        when {
            reason == SneakernetTransfer.ALREADY_CURRENT ->
                "This phone already has that policy, or a newer one."
            reason == SneakernetPolicy.OTHER_FAMILY ->
                "That policy is for a different family, so this phone did not apply it."
            reason == KEY_CHANGED ->
                "That policy is signed with a different key than this phone trusts. Pair this phone again."
            reason.startsWith(HARDENING_PREFIX) ->
                "This phone could not enforce that policy, so it was not applied."
            else -> "That policy did not verify, so this phone did not apply it."
        }

    private const val NOT_A_BUNDLE = "That file is not a Phone Diary bundle."
    private const val KEY_CHANGED = "key_changed"
    private const val HARDENING_PREFIX = "hardening_failed"
}
