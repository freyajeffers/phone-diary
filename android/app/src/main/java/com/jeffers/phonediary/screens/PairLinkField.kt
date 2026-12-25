package com.jeffers.phonediary.screens

import com.jeffers.phonediary.data.PairLinkRequest

/**
 * The code field after a link has been applied: what to show, and which tab is active.
 *
 * The three are kept together because a link changes all of them at once — a code fills
 * the field and leaves the refusal and the tab behind it, a refusal changes the words and
 * leaves the code the person had typed alone — and a tuple would make the caller assemble
 * them by position.
 */
internal data class PairLinkField(
    val code: String,
    val refusal: String,
    val recoveryTab: Boolean,
)

/**
 * The field after [request] arrives, or [current] when there is no request.
 *
 * A code fills the field, puts the tabs back on Pair and clears the refusal: a link is a
 * fresh reading of the field, so a square that was refused earlier is not about this code
 * and must not stay under it. A refusal leaves the code alone — the person may have been
 * typing one — and shows its sentence, which the field renders as its error.
 *
 * Pure, so the cold-start and warm-start paths can be tested without the screen.
 */
internal fun applyPairLink(
    request: PairLinkRequest?,
    current: PairLinkField,
): PairLinkField {
    if (request == null) return current
    val code = request.code
    return if (code != null) {
        PairLinkField(code, "", false)
    } else {
        current.copy(refusal = request.message.orEmpty())
    }
}
