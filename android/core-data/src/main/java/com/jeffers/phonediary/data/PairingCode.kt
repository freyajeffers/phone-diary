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
        val fromParameter = codeParameter(raw)?.let(::normalize)?.takeIf(::isCode)
        val found = if (fromParameter != null) listOf(fromParameter) else codesInWords(raw)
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
    private fun isCode(code: String): Boolean = code.length == LENGTH && code.all { it in ALPHABET }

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
     */
    fun fromUri(raw: String): String? = codeParameter(raw.trim())?.let(::normalize)?.takeIf(::isCode)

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
     */
    fun diagnose(raw: String): PairingDiagnosis {
        val typed = raw.trim()
        if (typed.isEmpty()) return PairingDiagnosis()
        val insideLink = codeParameter(typed)
        if (insideLink == null && "://" in typed) {
            return PairingDiagnosis(
                sentence = "That link didn't carry a pairing code. Ask the parent to send it again.",
            )
        }
        val code = normalize(insideLink ?: typed)
        if (code.isEmpty()) {
            return PairingDiagnosis(sentence = "That isn't a pairing code — $SHAPE.")
        }
        // A code pasted inside a message is a code: say what will be used and that the
        // rest is being ignored, instead of counting the message as a long code. A field
        // holding nothing but the code itself (ABCD-2345) is not "carved": it takes the
        // ordinary path below, so its sentence stays "Will pair with ...".
        val carved = carve(typed).takeIf { it.isNotEmpty() && it != code }
        if (carved != null) {
            return PairingDiagnosis(
                code = carved,
                sentence =
                    if (insideLink != null) {
                        "Code taken from that link. Will pair with ${format(carved)}."
                    } else {
                        "Found ${format(carved)} in what was pasted. The rest is ignored."
                    },
                fromLink = insideLink != null,
            )
        }
        // Length before the glyph scan, so the position in the sentence is always one of
        // the eight positions a code has. A pasted paragraph that happens to contain an O
        // is too long, not "wrong at the twenty-first character".
        if (code.length > LENGTH) {
            return PairingDiagnosis(sentence = "That is longer than a pairing code — $SHAPE.")
        }
        val wrong = code.indexOfFirst { it !in ALPHABET }
        if (wrong >= 0) return PairingDiagnosis(sentence = misread(code[wrong], wrong))
        val fromLink = insideLink != null
        return when {
            code.length < LENGTH ->
                PairingDiagnosis(sentence = "That code is not complete yet — $SHAPE.")
            else ->
                PairingDiagnosis(
                    code = code,
                    sentence =
                        if (fromLink) {
                            "Code taken from that link. Will pair with ${format(code)}."
                        } else {
                            "Will pair with ${format(code)}."
                        },
                    fromLink = fromLink,
                )
        }
    }

    /**
     * The `code` value of a link or a pasted query, exactly as it was written.
     *
     * Kept to the parameter rather than the whole URI so that a link, a message that
     * copied only `?code=…`, and a link with other parameters all read the same way. The
     * host is not consulted: a code is what the parameter holds, and the host only
     * decides which app screen a link opens.
     */
    private fun codeParameter(raw: String): String? {
        val query =
            when {
                '?' in raw -> raw.substringAfter('?')
                raw.startsWith("code=", ignoreCase = true) || "&code=" in raw.lowercase() -> raw
                else -> return null
            }
        val parameter =
            query
                .substringBefore('#')
                .split('&')
                .firstOrNull { it.substringBefore('=').trim().equals("code", ignoreCase = true) }
                ?: return null
        return parameter.substringAfter('=', missingDelimiterValue = "").trim().ifEmpty { null }
    }

    /**
     * One sentence naming the character that cannot be in a code, and what to do about it.
     *
     * A gap in the alphabet is a reading mistake, so the answer is the letter it was
     * probably meant to be — and where there is no such letter, the position to re-read
     * against the parent's screen.
     */
    private fun misread(
        glyph: Char,
        at: Int,
    ): String {
        val place =
            (at + 1).toString() +
                when (at) {
                    0 -> "st"
                    1 -> "nd"
                    2 -> "rd"
                    else -> "th"
                }
        val kind = if (glyph in '0'..'9') "digit" else "letter"
        val like = LOOKALIKES[glyph]
        return if (like == null) {
            "Codes never use the $kind $glyph. Check the $place character against the parent's screen."
        } else {
            "Codes never use the $kind $glyph. The $place character is probably the letter $like."
        }
    }
}
