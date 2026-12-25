package com.jeffers.phonediary.data

/**
 * What the pairing field should say about the characters in it.
 *
 * A diagnosis rather than a boolean because "that code is not valid" was the sentence
 * that made a parent re-read eight characters at random. Each rejection names the rule
 * that decided it, so the sentence can be traced back to the parser and a caller can act
 * on the kind of problem — ask for a new code, re-read one character, prefer the link —
 * without parsing English.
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
    /**
     * Which rule produced this. [Reason.Valid] exactly when [code] is not null; the empty
     * diagnosis for an untouched field is [Reason.Empty], not an error.
     */
    val reason: Reason = Reason.Empty,
) {
    /**
     * True when the field holds something that cannot be sent.
     *
     * Nothing typed yet is not a problem — the field is waiting, not wrong — so the empty
     * diagnosis stays quiet instead of colouring the field before anyone has typed.
     */
    val isProblem: Boolean get() = code == null && sentence.isNotEmpty()
}

/**
 * Why a pairing field is in the state it is in.
 *
 * The cases are the rules [PairingCode.diagnose] applies, in the order it applies them:
 * nothing typed; text with no code and no link; a link that is not a pairing link; a link
 * or text that is too short, too long, or holds one character the alphabet cannot contain;
 * and finally one usable code. There is no checksum or version case because a v0.5.8 code
 * is eight symbols with no embedded version or digest to check: the parser rejects a payload
 * that is not exactly one such code rather than pretending to verify one.
 */
enum class Reason {
    /** Nothing has been typed yet: the field is waiting, not wrong. */
    Empty,

    /** The text holds no code and is not a link. */
    Malformed,

    /** A web or phonediary link that carries no `code` parameter. */
    MissingCode,

    /**
     * A link that is not a web link and not `phonediary://pair`, or a deep link to another
     * host. A link that carries a usable code is still read for it: the code is the
     * credential, and the host only decides which screen a link opens.
     */
    WrongSchemeHost,

    /** Too few characters to be a code yet; more typing will fix it. */
    TooShort,

    /** More than one code's worth of characters: not a code and not a prefix of one. */
    TooLong,

    /** A character the server's alphabet cannot hold. */
    InvalidGlyph,

    /** One usable code, whether typed, carved out of a paste, or read from a link. */
    Valid,
}
