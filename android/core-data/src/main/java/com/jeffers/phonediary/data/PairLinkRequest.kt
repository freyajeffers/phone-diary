package com.jeffers.phonediary.data

/**
 * What a `phonediary://pair` intent carried: a code to put in the pairing field, or the
 * reason it could not be used.
 *
 * A link is a pointer, not a decision. This carries either the code or the words that
 * explain why there is none, and never pairs a phone: the consent tick and the button
 * stay the only things that can enrol this device.
 */
data class PairLinkRequest(
    /** The code to prefill, or null when the link carried none the alphabet accepts. */
    val code: String? = null,
    /** The sentence to show under the field when [code] is null. */
    val message: String? = null,
    /**
     * Increases on every link, so a screen that already shows one hears a repeated code as
     * a new request instead of as the state it had a moment ago.
     */
    val serial: Long = 0,
)

/**
 * Reads the link an app intent carried.
 *
 * Only this app's own `phonediary://pair` link is answered as a link: an intent that is
 * not it is a refusal even when the query happens to carry a code, because a link from
 * another app must not be able to fill this one's pairing field. Text that carries no
 * scheme at all is read for a code the way the code field reads a paste, so a bare code
 * or a forwarded URL without its scheme still works; a link-shaped string with a damaged
 * code gets the diagnosis for that code rather than an empty field.
 *
 * @return the request, or null when [uri] carries no link (no data, or blank), which the
 *   caller should ignore instead of showing an error for it.
 */
fun parsePairLinkIntent(uri: String?): PairLinkRequest? {
    val raw = uri?.trim().orEmpty()
    if (raw.isEmpty()) return null
    // Strict on purpose: the app only answers its own link, and a link to another host is
    // a refusal rather than a code — even when the code in it is good, because the intent
    // is not this app's to fill this field with. Text with no scheme is read the way the
    // code field reads a paste, so a bare code still works.
    val diagnosis = PairingCode.diagnoseLink(raw)
    return if (diagnosis.code != null) {
        PairLinkRequest(code = diagnosis.code)
    } else {
        PairLinkRequest(message = diagnosis.sentence)
    }
}
