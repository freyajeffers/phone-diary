package com.jeffers.phonediary.admin

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * RFC 8785 JSON Canonicalization, as much of it as a Rekor SET needs (R9-CR-03).
 *
 * The SET is signed over bytes. If the phone verified the signature and then re-read the
 * document from a *re-serialisation*, the signature would prove nothing about the fields the
 * phone acted on: a different but equally valid encoding of the same object, or an extra field
 * the verifier ignores, could be swapped in after the fact. So the check is the opposite shape —
 * re-canonicalise the parsed object and require the bytes to be identical to the ones that were
 * signed. Nothing can be added, dropped, reordered or re-escaped without the comparison failing.
 *
 * The rules used here are JCS's: object members sorted by UTF-16 code unit, strings escaped
 * minimally, numbers in the ECMAScript form. Rekor's SET carries integers and strings, so the
 * number rule is the integer case; a non-integral number is refused rather than approximated.
 */
object JcsCanonical {
    fun canonicalize(element: JsonElement): String = buildString { write(this, element) }

    private fun write(
        out: StringBuilder,
        element: JsonElement,
    ) {
        when (element) {
            is JsonObject -> writeObject(out, element)
            is JsonArray -> writeArray(out, element)
            is JsonNull -> out.append("null")
            is JsonPrimitive -> writePrimitive(out, element)
        }
    }

    private fun writeObject(
        out: StringBuilder,
        element: JsonObject,
    ) {
        out.append('{')
        element.keys
            .sortedWith(::compareCodeUnits)
            .forEachIndexed { index, key ->
                if (index > 0) out.append(',')
                writeString(out, key)
                out.append(':')
                write(out, element.getValue(key))
            }
        out.append('}')
    }

    private fun writeArray(
        out: StringBuilder,
        element: JsonArray,
    ) {
        out.append('[')
        element.forEachIndexed { index, item ->
            if (index > 0) out.append(',')
            write(out, item)
        }
        out.append(']')
    }

    private fun writePrimitive(
        out: StringBuilder,
        element: JsonPrimitive,
    ) {
        val content = element.content
        when {
            element.isString -> writeString(out, content)
            content == "true" || content == "false" -> out.append(content)
            else -> out.append(canonicalNumber(content))
        }
    }

    private fun canonicalNumber(content: String): String {
        val integral = content.toLongOrNull()
        require(integral != null) { "the SET carries a number that is not an integer: $content" }
        return integral.toString()
    }

    private fun writeString(
        out: StringBuilder,
        value: String,
    ) {
        out.append('"')
        value.forEach { character ->
            when {
                character == '"' -> out.append("\\\"")
                character == '\\' -> out.append("\\\\")
                character == '\b' -> out.append("\\b")
                character == '\u000C' -> out.append("\\f")
                character == '\n' -> out.append("\\n")
                character == '\r' -> out.append("\\r")
                character == '\t' -> out.append("\\t")
                character < ' ' -> out.append("\\u").append("%04x".format(character.code))
                else -> out.append(character)
            }
        }
        out.append('"')
    }

    /** UTF-16 code unit order, which is `String.compareTo` in Kotlin. */
    private fun compareCodeUnits(
        left: String,
        right: String,
    ): Int = left.compareTo(right)
}
