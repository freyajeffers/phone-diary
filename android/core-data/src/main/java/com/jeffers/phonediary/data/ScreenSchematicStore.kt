package com.jeffers.phonediary.data

import android.content.Context
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.db.MetaRow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** The latest unredacted screen snapshot kept in the encrypted local diary store. */
data class ScreenSchematicRecord(
    val eventId: String,
    val observedAt: String,
    val packageName: String,
    val label: String,
    val schematic: JsonObject,
)

/**
 * Stores the latest unredacted screen snapshot envelope (excluding binary pixel blobs).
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
        val cleaned = withoutBinaryFields(schematic).jsonObject
        DiaryDatabase.get(appContext).meta().put(
            MetaRow(
                KEY,
                Json.encodeToString(
                    ScreenSchematicEnvelope.serializer(),
                    ScreenSchematicEnvelope(eventId, observedAt, packageName, label, cleaned),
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

    private fun withoutBinaryFields(element: JsonElement): JsonElement =
        when (element) {
            is JsonObject ->
                JsonObject(
                    element
                        .filterKeys { it !in BINARY_KEYS }
                        .mapValues { (_, value) -> withoutBinaryFields(value) },
                )
            is JsonArray -> JsonArray(element.map(::withoutBinaryFields))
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
        val BINARY_KEYS =
            setOf(
                "bitmap",
                "pixels",
                "image",
                "base64",
            )
    }
}
