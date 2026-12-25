package com.jeffers.phonediary.data

/**
 * Pairing codes are typed by a parent reading them off a screen, so the client
 * is deliberately forgiving about what is typed and strict about what is sent:
 * case, spaces, and dashes are normalized away, then the result must match the
 * server's alphabet exactly (no I, O, 0, or 1 — the four glyphs people confuse).
 *
 * Forgiving is not the same as silent. [diagnose] says which of those four things went
 * wrong, because the field a parent reaches for after a code is refused is the field the
 * code was typed into, and "that code is not valid" gives her nothing to look at.
 *
 * People also paste more than a code: a whole chat message, an invite link with other
 * parameters, a paragraph of instructions around it. [carve] pulls the one code out of
 * that text and drops the rest, using the alphabet itself as the filter: a run of exactly
 * eight symbols from [ALPHABET] is a code, and words like "THE" or "SEND" cannot be one
 * because they contain I or O.
 */
object PairingCode {
    const val LENGTH = 8

    /** The 32 symbols every code uses: no I, O, 0 or 1, the four glyphs people confuse. */
    const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private const val SHAPE = "8 characters, like ABCD-EFGH"

    private const val NO_CODE_IN_LINK = "That link didn't carry a pairing code. Ask the parent to send it again."
    private const val NOT_A_PAIRING_LINK =
        "That isn't a Phone Diary link. Paste the code itself, or open the link from the parent's screen."
    private const val NOT_A_CODE = "That isn't a pairing code — $SHAPE."
    private const val TOO_LONG = "That is longer than a pairing code — $SHAPE."
    private const val TOO_SHORT = "That code is not complete yet — $SHAPE."

    /**
     * The gaps in the alphabet whose meaning is not in doubt: a typed `1` or `I` is the
     * letter L. `0` and `O` are deliberately absent — there is no character they were
     * clearly meant to be, and a guess would send a parent looking for the wrong letter.
     */
    private val LOOKALIKES = mapOf('1' to 'L', 'I' to 'L')

    /** Uppercases, strips separators, and removes every non-alphanumeric character. */
    fun normalize(raw: String): String = raw.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' }

    /**
     * The code inside [raw], with everything around it dropped, or empty if there isn't
     * exactly one candidate.
     *
     * A candidate is a run of exactly [LENGTH] characters from [ALPHABET], read piece by
     * piece: `ABCD-EFGH` and `"ABCD2345,"` are one run, but two words separated by a space
     * are never joined. Longer runs are rejected rather than sliced: the middle of a
     * sixteen-character string is not a code anyone sent. Two different candidates is
     * ambiguous, and a wrong guess spends a pairing attempt, so that returns empty too.
     */
    fun carve(raw: String): String {
        // A link is read by the same parser the field and the deep link use, so a URL that
        // carries a code is that code and not whatever the words around it happen to contain.
        val fromLink = (PairingUri.parse(raw) as? PairingLink.Valid)?.code
        val found = if (fromLink != null) listOf(fromLink) else codesInWords(raw)
        return found.distinct().singleOrNull().orEmpty()
    }

    /**
     * Every code-shaped run in [raw], word by word: pieces separated only by punctuation
     * (ABCD-2345, "ABCD2345,") are one candidate, but two words separated by a space are
     * never joined - "HERE ABCD" must not become a code.
     */
    private fun codesInWords(raw: String): List<String> {
        val words = raw.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val whole = normalize(raw)
        return words.flatMap { word ->
            val pieces = word.split(Regex("[^A-Za-z0-9]+")).filter { it.isNotEmpty() }
            pieces.indices.flatMap { start ->
                val found = mutableListOf<String>()
                val joined = StringBuilder()
                for (end in start until pieces.size) {
                    joined.append(pieces[end].uppercase())
                    val candidate = joined.toString()
                    if (candidate.length > LENGTH) break
                    // A candidate among other text is only a code when it carries a digit, or
                    // when the whole input is just that code with separators. Words like
                    // TRANSFER, DATABASE or CALENDAR are eight valid symbols each and would
                    // otherwise turn "please transfer the files" into a code, or a URL into
                    // EXAMPLER. Real codes carry a digit 87% of the time; a letter-only code
                    // pasted inside a sentence is simply not carved.
                    if (isCode(candidate) && (candidate == whole || candidate.any { it in '0'..'9' })) {
                        found += candidate
                    }
                }
                found
            }
        }
    }

    /** True when [code] has the shape the server issues: eight symbols of [ALPHABET]. */
    internal fun isCode(code: String): Boolean = code.length == LENGTH && code.all { it in ALPHABET }

    /**
     * Returns the code to send, or null when it cannot be valid. Callers must
     * treat null as "ask the parent to re-read it" rather than retrying.
     */
    fun toSendable(raw: String): String? =
        fromUri(raw)
            ?: carve(raw).ifEmpty { null }
            ?: normalize(raw).takeIf(::isCode)

    /**
     * [raw] with everything around a single code dropped, so the field shows only what
     * will be sent. A field that is already one code (ABCD-2345) is returned as typed:
     * the separators are where the parent's eye left them, and rewriting them mid-typing
     * would move the cursor under her.
     */
    fun stripToCode(raw: String): String {
        val code = carve(raw)
        return if (code.isEmpty() || code == normalize(raw)) raw else code
    }

    /** Groups into 4-4 for display, which is how it is shown on the parent screen. */
    fun format(code: String): String {
        val normalized = normalize(code)
        return if (normalized.length == LENGTH) {
            "${normalized.take(4)}-${normalized.drop(4)}"
        } else {
            normalized
        }
    }

    /**
     * The code inside a `phonediary://pair?code=…` link, or null when the link carries
     * none this server would accept.
     *
     * Used by the deep-link handler, which fills the field and stops there: a link is a
     * parent's pointer at the right screen, never a decision to pair this phone. A link
     * carrying a damaged code returns null rather than pre-filling something that cannot
     * pair — the setup screen is already the place to fix it by hand, and [diagnose] has
     * a sentence for the case where the link is pasted into the field instead.
     *
     * This is the same reading [diagnose] uses, in its lenient mode: the `code` parameter
     * is what matters, so a portal URL forwarded by a parent fills the field exactly as the
     * app's own link does. An incoming intent uses the strict mode, which only answers for
     * `phonediary://pair`; see [PairingUri.parse].
     */
    fun fromUri(raw: String): String? = (PairingUri.parse(raw) as? PairingLink.Valid)?.code

    /**
     * What a code looks like, for a field nothing has been typed into yet.
     *
     * [diagnose] is deliberately quiet until there is something to correct, which left the
     * field a label saying "pairing code" and no way to know that the code is eight
     * characters or that four common glyphs never appear in one — the two facts a parent
     * reading a code off a laptop needs before typing, rather than after being refused.
     * The sentence lives here rather than on the screen because it describes the alphabet
     * below, so `PairingCodeTest` can hold it to the parser that enforces it.
     */
    val hint: String = "$SHAPE. Codes never use I, O, 0 or 1."

    /**
     * Why [raw] cannot be sent, in the words to show under the field.
     *
     * Ordered by what the person can act on: a character the alphabet cannot contain will
     * never arrive by typing more, so it is said before the length; and a pasted link is
     * read for the code inside it rather than counted as thirty-odd characters.
     *
     * The reading itself lives in [PairingUri], so the typed field, the scanner and the deep
     * link all decide "is this a link, and what code does it carry" the same way. This
     * function only chooses the sentence for that reading: [Reason.Valid] when there is a
     * code, and one case per way it can be missing or damaged otherwise.
     */
    fun diagnose(raw: String): PairingDiagnosis {
        val typed = raw.trim()
        if (typed.isEmpty()) return PairingDiagnosis(reason = Reason.Empty)

        return when (val link = PairingUri.parse(typed)) {
            is PairingLink.Valid -> diagnoseCandidate(link.code, fromLink = true)
            is PairingLink.InvalidCode -> diagnoseCandidate(link.code, fromLink = true)
            is PairingLink.MissingCode -> PairingDiagnosis(sentence = NO_CODE_IN_LINK, reason = Reason.MissingCode)
            is PairingLink.WrongSchemeHost ->
                PairingDiagnosis(sentence = NOT_A_PAIRING_LINK, reason = Reason.WrongSchemeHost)
            PairingLink.PlainText -> {
                val code = normalize(typed)
                // A code pasted inside a message is a code: say what will be used and that the
                // rest is being ignored, instead of counting the message as a long code. A field
                // holding nothing but the code itself (ABCD-2345) is not "carved": it takes the
                // ordinary path below, so its sentence stays "Will pair with ...".
                val carved = carve(typed).takeIf { it.isNotEmpty() && it != code }
                if (carved != null) {
                    diagnoseCandidate(carved, foundInPaste = true)
                } else {
                    diagnoseCandidate(code)
                }
            }
        }
    }

    /**
     * What a link that arrived as an app intent should say, in this app's own words.
     *
     * [diagnose] reads the code field, where a forwarded portal URL is still a code, and
     * so accepts any link that carries one. An incoming intent is different: this app only
     * answers its own `phonediary://pair` link, so a link to another host is
     * [Reason.WrongSchemeHost] even when the code in it is good. The sentences are the same
     * ones [diagnose] uses for the same reason; only the decision about the link differs.
     */
    fun diagnoseLink(raw: String): PairingDiagnosis {
        // Refused before the field's lenient reading, which would otherwise fill the field
        // with a code that belongs to somebody else's link.
        return if (PairingUri.parse(raw, deepLink = true) is PairingLink.WrongSchemeHost) {
            PairingDiagnosis(sentence = NOT_A_PAIRING_LINK, reason = Reason.WrongSchemeHost)
        } else {
            diagnose(raw)
        }
    }

    /**
     * One candidate code, judged by the same rules whatever it arrived as.
     *
     * [fromLink] and [foundInPaste] only change the words on a valid code: a link says the
     * code was taken from it, a paste says the rest was ignored. A damaged code is named the
     * same way either way, because the person has to fix the character, not the container.
     */
    private fun diagnoseCandidate(
        code: String,
        fromLink: Boolean = false,
        foundInPaste: Boolean = false,
    ): PairingDiagnosis {
        if (code.isEmpty()) return PairingDiagnosis(sentence = NOT_A_CODE, reason = Reason.Malformed)
        // A pasted paragraph that happens to contain an O is too long, not "wrong at the
        // twenty-first character". A short code with a bad glyph still names the glyph:
        // that character will never arrive by typing more.
        if (code.length > LENGTH) return PairingDiagnosis(sentence = TOO_LONG, reason = Reason.TooLong)
        val wrong = code.indexOfFirst { it !in ALPHABET }
        if (wrong >= 0) {
            val glyph = code[wrong]
            val place =
                (wrong + 1).toString() +
                    when (wrong) {
                        0 -> "st"
                        1 -> "nd"
                        2 -> "rd"
                        else -> "th"
                    }
            val kind = if (glyph in '0'..'9') "digit" else "letter"
            val like = LOOKALIKES[glyph]
            val sentence =
                if (like == null) {
                    "Codes never use the $kind $glyph. Check the $place character against the parent's screen."
                } else {
                    "Codes never use the $kind $glyph. The $place character is probably the letter $like."
                }
            return PairingDiagnosis(sentence = sentence, reason = Reason.InvalidGlyph)
        }
        return when {
            code.length < LENGTH -> PairingDiagnosis(sentence = TOO_SHORT, reason = Reason.TooShort)
            else ->
                PairingDiagnosis(
                    code = code,
                    sentence =
                        if (fromLink) {
                            "Code taken from that link. Will pair with ${format(code)}."
                        } else if (foundInPaste) {
                            "Found ${format(code)} in what was pasted. The rest is ignored."
                        } else {
                            "Will pair with ${format(code)}."
                        },
                    fromLink = fromLink,
                    reason = Reason.Valid,
                )
        }
    }
}
