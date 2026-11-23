package com.jeffers.phonediary.data

/**
 * Pairing codes are typed by a parent reading them off a screen, so the client
 * is deliberately forgiving about what is typed and strict about what is sent:
 * case, spaces, and dashes are normalized away, then the result must match the
 * server's alphabet exactly (no I, O, 0, or 1 — the four glyphs people confuse).
 */
object PairingCode {
    const val LENGTH = 8
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

    /** Uppercases, strips separators, and removes every non-alphanumeric character. */
    fun normalize(raw: String): String = raw.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' }

    /** True when [raw] normalizes to a code the server would accept. */
    fun isValid(raw: String): Boolean {
        val code = normalize(raw)
        return code.length == LENGTH && code.all { it in ALPHABET }
    }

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
}
