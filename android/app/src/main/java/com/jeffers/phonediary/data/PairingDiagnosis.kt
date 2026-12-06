package com.jeffers.phonediary.data

/**
 * What the pairing field should say about the characters in it.
 *
 * A diagnosis rather than a boolean because "that code is not valid" was the sentence
 * that made a parent re-read eight characters at random. The things that go wrong have
 * nothing in common except that they are not the code: too few characters, too many, one
 * character the server's alphabet cannot contain, and the whole invite link pasted in
 * place of the code. Each gets a sentence, and every sentence names the thing to change.
 *
 * Pure data: the words are built by [PairingCode.diagnose], which owns the alphabet and
 * the rules, so this can be compared and asserted on without an Android runtime.
 */
data class PairingDiagnosis(
    /** The code to send, or null when there is nothing usable in the field yet. */
    val code: String? = null,
    /** The sentence under the field; empty when there is nothing to say. */
    val sentence: String = "",
    /** True when [code] was read out of a pasted invite link rather than typed. */
    val fromLink: Boolean = false,
) {
    /**
     * True when the field holds something that cannot be sent.
     *
     * Nothing typed yet is not a problem — the field is waiting, not wrong — so the empty
     * diagnosis stays quiet instead of colouring the field before anyone has typed.
     */
    val isProblem: Boolean get() = code == null && sentence.isNotEmpty()
}
