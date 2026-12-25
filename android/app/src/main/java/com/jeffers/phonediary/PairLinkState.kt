package com.jeffers.phonediary

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jeffers.phonediary.data.PairLinkRequest
import com.jeffers.phonediary.data.parsePairLinkIntent

/**
 * The link this app was given: a code to fill in, or the sentence explaining why there
 * isn't one.
 *
 * Held by the activity rather than by the screen because the same link arrives in the two
 * ways a link can: as the intent that started the app, and later through [onNewIntent]
 * while it is already running. The serial lets the screen hear each arrival separately,
 * so tapping the same link twice still re-reads it instead of looking like the state it
 * already had, and a link that was refused shows its sentence rather than leaving the
 * field empty with no explanation.
 */
internal class PairLinkState {
    /** The latest request, or null when no link has arrived yet. */
    var request by mutableStateOf<PairLinkRequest?>(null)
        private set

    private var serial = 0L

    /**
     * Records the link [uri] carries and returns it, or returns null when [uri] carries
     * no link at all — in which case the last request is left alone, so a different intent
     * (a tab, a notice) does not erase a link that is already on screen.
     */
    fun onLink(uri: String?): PairLinkRequest? {
        val parsed = parsePairLinkIntent(uri) ?: return null
        serial += 1
        request = parsed.copy(serial = serial)
        return request
    }
}
