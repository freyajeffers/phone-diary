package com.jeffers.phonediary.security

/**
 * The fields of a WebAuthn `clientDataJSON` that matter to a co-signature.
 *
 * A browser writes a small flat JSON object (`type`, `challenge`, `origin`, `crossOrigin`),
 * and all this parser needs is its string members. It is written out rather than borrowed from
 * an Android JSON class because the verification must run on a plain JVM in the unit gate where
 * `org.json` is a stub that returns nothing, and because a lenient parser that accepted a
 * duplicate `challenge` key would let two parties see two different challenges in one message.
 */
internal object ClientDataJson {
    /** The object's string members, or null when the bytes are not one flat string-valued object. */
    fun parse(text: String): Map<String, String>? {
        val fields = mutableMapOf<String, String>()
        var index = skipSpace(text, 0)
        if (text.getOrNull(index) != '{') return null
        index = skipSpace(text, index + 1)
        if (text.getOrNull(index) == '}') return if (skipSpace(text, index + 1) == text.length) fields else null
        val read = readMembers(text, index, fields) ?: return null
        return if (read == text.length) fields else null
    }

    private fun readMembers(
        text: String,
        start: Int,
        fields: MutableMap<String, String>,
    ): Int? {
        var index = start
        while (true) {
            val name = readString(text, index) ?: return null
            index = skipSpace(text, name.second)
            if (text.getOrNull(index) != ':') return null
            index = skipSpace(text, index + 1)
            val cursor =
                if (text.getOrNull(index) == '"') {
                    if (fields.containsKey(name.first)) return null
                    val value = readString(text, index) ?: return null
                    index = value.second
                    fields[name.first] = value.first
                    index
                } else {
                    val end = skipLiteral(text, index)
                    if (end == index) return null
                    end
                }
            index = skipSpace(text, cursor)
            when (text.getOrNull(index)) {
                ',' -> index = skipSpace(text, index + 1)
                '}' -> return index + 1
                else -> return null
            }
        }
    }

    private fun readString(
        text: String,
        start: Int,
    ): Pair<String, Int>? {
        if (text.getOrNull(start) != '"') return null
        val out = StringBuilder()
        var index = start + 1
        while (index < text.length) {
            val character = text[index]
            when (character) {
                '"' -> return out.toString() to index + 1
                '\\' -> {
                    val escape = readEscape(text, index + 1) ?: return null
                    out.append(escape.first)
                    index = escape.second
                }
                else -> {
                    if (character < ' ') return null
                    out.append(character)
                    index += 1
                }
            }
        }
        return null
    }

    private fun readEscape(
        text: String,
        start: Int,
    ): Pair<String, Int>? {
        if (start >= text.length) return null
        return when (val marker = text[start]) {
            '"', '\\', '/' -> marker.toString() to start + 1
            'b' -> "\b" to start + 1
            'f' -> "\u000C" to start + 1
            'n' -> "\n" to start + 1
            'r' -> "\r" to start + 1
            't' -> "\t" to start + 1
            'u' -> readUnicodeEscape(text, start + 1)
            else -> null
        }
    }

    private fun readUnicodeEscape(
        text: String,
        start: Int,
    ): Pair<String, Int>? {
        val end = start + 4
        if (end > text.length) return null
        val hex = text.substring(start, end)
        if (hex.any { it !in "0123456789abcdefABCDEF" }) return null
        return hex.toInt(16).toChar().toString() to end
    }

    /** A non-string literal (number, boolean, null); its bytes are skipped, never interpreted. */
    private fun skipLiteral(
        text: String,
        start: Int,
    ): Int {
        var index = start
        while (index < text.length && text[index] !in ",} \t\r\n") index += 1
        return index
    }

    private fun skipSpace(
        text: String,
        start: Int,
    ): Int {
        var index = start
        while (index < text.length && text[index] in " \t\r\n") index += 1
        return index
    }
}
