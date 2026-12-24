package com.jeffers.phonediary.data

import android.content.Context
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.db.MetaRow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** The latest content-free screen schematic kept in the encrypted local diary store. */
data class ScreenSchematicRecord(
    val eventId: String,
    val observedAt: String,
    val packageName: String,
    val label: String,
    val schematic: JsonObject,
)

/**
 * Stores only the structural screen envelope. Screen text and pixels never enter this store.
 * The value is a single encrypted meta row so the viewer has no dependency on the upload queue.
 */
class ScreenSchematicStore(
    context: Context,
) {
    private val appContext = context.applicationContext

    fun save(
        eventId: String,
        observedAt: String,
        packageName: String,
        label: String,
        schematic: JsonObject,
    ) {
        val sanitized = structuralOnly(schematic).jsonObject
        DiaryDatabase.get(appContext).meta().put(
            MetaRow(
                KEY,
                Json.encodeToString(
                    ScreenSchematicEnvelope.serializer(),
                    ScreenSchematicEnvelope(eventId, observedAt, packageName, label, sanitized),
                ),
            ),
        )
    }

    fun latest(): ScreenSchematicRecord? =
        runCatching {
            DiaryDatabase
                .get(appContext)
                .meta()
                .value(KEY)
                ?.let { Json.decodeFromString(ScreenSchematicEnvelope.serializer(), it) }
                ?.let { ScreenSchematicRecord(it.eventId, it.observedAt, it.packageName, it.label, it.schematic) }
        }.getOrNull()

    private fun structuralOnly(element: JsonElement): JsonElement =
        when (element) {
            is JsonObject ->
                JsonObject(
                    element
                        .filterKeys { it !in FORBIDDEN_KEYS }
                        .mapValues { (_, value) -> structuralOnly(value) },
                )
            is JsonArray -> JsonArray(element.map(::structuralOnly))
            else -> element
        }

    @kotlinx.serialization.Serializable
    private data class ScreenSchematicEnvelope(
        val eventId: String,
        val observedAt: String,
        val packageName: String,
        val label: String,
        val schematic: JsonObject,
    )

    private companion object {
        const val KEY = "latest_screen_schematic_v1"
        val FORBIDDEN_KEYS =
            setOf(
                "text",
                "screen_text",
                "contentDescription",
                "content_description",
                "hint",
                "error",
                "bitmap",
                "pixels",
                "image",
                "base64",
            )
    }
}
