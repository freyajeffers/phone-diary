package com.jeffers.phonediary.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * A stored payload, read without dropping anything.
 *
 * The audit's promise is that an expanded row shows *every* key of an event, including ones
 * this build has never heard of -- a payload is the app's own JSON and a later version may
 * have written a field this one does not name. So the reader keeps the whole [JsonObject] and
 * renders each value verbatim rather than decoding into a typed shape that would silently
 * discard what it does not know.
 *
 * It never throws: a row whose payload is not JSON at all is [Broken] with the reason, which
 * the audit reports as a broken row rather than as a crash on a screen.
 */
object DiaryPayload {
    /** A parsed payload: an object with every key kept, or the reason it is not one. */
    sealed interface Parsed {
        data class Object(
            val json: JsonObject,
            /** Every key, sorted, rendered verbatim. */
            val entries: List<Pair<String, String>>,
        ) : Parsed {
            fun text(key: String): String? = (json[key] as? JsonPrimitive)?.contentOrNull

            fun instant(key: String): Long? =
                text(key)?.let { value ->
                    runCatching {
                        java.time.Instant
                            .parse(value)
                            .toEpochMilli()
                    }.getOrNull()
                }
        }

        data class Broken(
            val reason: String,
        ) : Parsed
    }

    private val reader = Json { ignoreUnknownKeys = true }

    /** The payload as an object with every key, or the reason it is not one. Never throws. */
    fun parse(payload: String): Parsed =
        runCatching { reader.parseToJsonElement(payload) }
            .map { element ->
                when (element) {
                    is JsonObject ->
                        Parsed.Object(
                            element,
                            element.entries
                                .sortedBy { entry -> entry.key }
                                .map { entry -> entry.key to render(entry.value) },
                        )
                    else -> Parsed.Broken("it is not a JSON object")
                }
            }.getOrElse { error -> Parsed.Broken(error.message?.take(120) ?: "it is not JSON") }

    /** A payload value as text: strings bare, everything else in its JSON form. */
    fun render(element: JsonElement): String =
        when (element) {
            is JsonPrimitive -> element.contentOrNull ?: element.toString()
            else -> element.toString()
        }
}
