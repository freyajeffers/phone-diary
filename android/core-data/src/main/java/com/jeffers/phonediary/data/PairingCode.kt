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

    /** True when [raw] normalizes to a code the server would accept. */
    fun isValid(raw: String): Boolean = toSendable(raw) != null

    /**
     * Returns the code to send, or null when it cannot be valid. Callers must
     * treat null as "ask the parent to re-read it" rather than retrying.
     */
    fun toSendable(raw: String): String? =
        normalize(raw).takeIf { code ->
            code.length == LENGTH && code.all { it in ALPHABET }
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
    fun fromUri(raw: String): String? = codeParameter(raw.trim())?.let(::toSendable)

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
