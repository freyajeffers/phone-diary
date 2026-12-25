package com.jeffers.phonediary.data

/**
 * One reading of a pairing link, shared by the typed field, the scanner and the deep link.
 *
 * A pairing code travels in a URL: the square the parent's screen shows is
 * `phonediary://pair?code=…`, the portal may hand over its own web URL with the same
 * parameter, and a parent pastes any of those into the code field. Before this existed,
 * [PairingCode.fromUri] and the prose reading in [PairingCode.diagnose] each split a query
 * with their own ad-hoc code, so the field and the scanner could disagree about which URL
 * counted. This is the one reading: anything carrying a `code` parameter goes through here,
 * and [PairingCode.diagnose] reports why a link that cannot be used is not usable.
 *
 * Two policies, because a link is read for two different things:
 *
 * - [parse] with [deepLink] false is what the code field and [PairingCode.fromUri] use. The
 *   code is the credential, so a link that carries one is read for it whatever the host says —
 *   a portal URL forwarded by a parent is still the parent's code — and a link with a damaged
 *   code is [InvalidCode] rather than silently dropped.
 * - [parse] with [deepLink] true is what an incoming intent should use. The app only answers
 *   its own `phonediary://pair` link, so any other scheme or host is [WrongSchemeHost] even
 *   when the query happens to carry a code.
 *
 * [InvalidCode] is the parser's statement that a `code` parameter is present and is not a
 * code; [PairingCode.diagnose] narrows it to [Reason.TooShort] or [Reason.InvalidGlyph],
 * which is what the person can do about it.
 *
 * A link with no usable code is [MissingCode] for a web link, or for a `phonediary://pair`
 * link, and [WrongSchemeHost] for any other scheme or host, because "this is not a pairing
 * link" is more useful than "it has no code" when the link is not ours at all. Text that is
 * not a link is [PlainText]; the field's prose carving handles that, and this parser
 * deliberately does not carve, so it never decides what a sentence means.
 */
sealed interface PairingLink {
    /** A link that carries one usable code, already in canonical form. */
    data class Valid(
        val code: String,
        val scheme: String?,
        val host: String?,
    ) : PairingLink

    /** A link whose `code` parameter is present but is not a code the alphabet accepts. */
    data class InvalidCode(
        val code: String,
        val scheme: String?,
        val host: String?,
    ) : PairingLink

    /** A web link, or a `phonediary://pair` link, that carries no `code` parameter. */
    data class MissingCode(
        val scheme: String?,
        val host: String?,
    ) : PairingLink

    /**
     * A link that is not a web link and not `phonediary://pair`, or a deep link to another
     * host. The scheme and host are kept so a caller can say which part was wrong.
     */
    data class WrongSchemeHost(
        val scheme: String?,
        val host: String?,
    ) : PairingLink

    /** Text that is not a link or query; the caller carves a code out of it, if there is one. */
    data object PlainText : PairingLink
}

/**
 * Reads the `code` out of a pairing link, without touching `android.net.Uri` so the whole
 * rule set is testable in a plain JVM unit test (where the framework Uri is a stub).
 */
object PairingUri {
    /** The scheme and host this app answers. */
    const val SCHEME = "phonediary"
    const val HOST = "pair"

    private val withAuthority = Regex("""^([A-Za-z][A-Za-z0-9+.-]*)://([^/?#]*)(.*)$""")
    private val schemeInText = Regex("""([A-Za-z][A-Za-z0-9+.-]*)://""")

    /**
     * Reads [raw] as a link.
     *
     * @param deepLink true for an incoming app intent: only `phonediary://pair` is this
     *   app's, so a different scheme or host is [PairingLink.WrongSchemeHost] instead of
     *   being read for its code. The code field passes false, where a forwarded portal URL
     *   is still a code.
     */
    fun parse(
        raw: String,
        deepLink: Boolean = false,
    ): PairingLink {
        val text = raw.trim()
        if (text.isEmpty()) return PairingLink.PlainText
        val link = extract(text) ?: return PairingLink.PlainText
        if (deepLink && (link.scheme != SCHEME || link.host != HOST)) {
            return PairingLink.WrongSchemeHost(link.scheme, link.host)
        }
        val parameter = link.query?.let { queryParameter(it, "code") }
        if (parameter == null || parameter.isEmpty()) {
            return when {
                link.scheme == null || link.scheme == "http" || link.scheme == "https" ->
                    PairingLink.MissingCode(link.scheme, link.host)
                link.scheme == SCHEME && link.host == HOST -> PairingLink.MissingCode(link.scheme, link.host)
                else -> PairingLink.WrongSchemeHost(link.scheme, link.host)
            }
        }
        val code = PairingCode.normalize(parameter)
        return if (PairingCode.isCode(code)) {
            PairingLink.Valid(code, link.scheme, link.host)
        } else {
            PairingLink.InvalidCode(code, link.scheme, link.host)
        }
    }

    /** A link and its query, or null when the text is not link-shaped at all. */
    private fun extract(text: String): Link? {
        val scheme = schemeInText.find(text)
        if (scheme != null) {
            val start = scheme.range.first
            // A URL pasted into a sentence ends where the sentence does; taking the whole
            // rest would fold trailing words into the code and call a good link too long.
            val afterScheme = text.substring(start)
            val end = afterScheme.indexOfFirst { it.isWhitespace() }
            return parseToken(text.substring(start, if (end < 0) text.length else start + end))
        }
        // A query pasted with or without its scheme: "?code=…", "code=…", or a scheme-less
        // URL whose query names the code.
        if (text.startsWith("?") || text.startsWith("code=", ignoreCase = true)) {
            return Link(null, null, text.substringBefore('#').removePrefix("?").ifEmpty { null })
        }
        val question = text.indexOf('?')
        if (question >= 0) {
            val head = text.substring(0, question)
            val looksLikeUrl = head.isEmpty() || head.any { it == '.' || it == '/' || it == '=' }
            if (looksLikeUrl) {
                return Link(null, null, text.substring(question + 1).substringBefore('#').ifEmpty { null })
            }
        }
        return null
    }

    /** Splits one token into scheme, authority and query. */
    private fun parseToken(token: String): Link {
        withAuthority.matchEntire(token)?.let { match ->
            val scheme = match.groupValues[1].lowercase()
            val host = match.groupValues[2].substringBefore(':').ifEmpty { null }
            // Everything after the scheme is path, query and fragment; only the query
            // carries parameters, and it starts at the first "?" after the path.
            val afterFragment = match.groupValues[3].substringBefore('#')
            val query = afterFragment.substringAfter('?', "").ifEmpty { null }
            return Link(scheme, host, query)
        }
        val query = token.substringBefore('#').ifEmpty { null }
        return Link(null, null, query)
    }

    /** The value of the first `code` parameter, or null when the query has none. */
    private fun queryParameter(
        query: String,
        key: String,
    ): String? {
        val parameter =
            query.split('&').firstOrNull { part ->
                part.substringBefore('=').trim().equals(key, ignoreCase = true)
            } ?: return null
        return parameter.substringAfter('=', missingDelimiterValue = "").trim()
    }

    /** A link is a scheme, an optional authority and the query that follows it. */
    private data class Link(
        val scheme: String?,
        val host: String?,
        val query: String?,
    )
}
