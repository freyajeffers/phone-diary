package com.jeffers.phonediary.device

import android.content.Context
import android.os.BatteryManager
import android.provider.Settings
import com.jeffers.phonediary.data.PhoneDiaryApi
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Collects one bounded, status-bearing context line per sync. */
object ContextSnapshotCollector {
    const val MAX_BYTES = 1_024
    const val MAX_FIELDS = 16
    const val DEFAULT_MIN_SECONDS = 900
    val FIELD_NAMES =
        setOf(
            "battery_pct",
            "is_charging",
            "battery_saver",
            "network_type",
            "dnd_mode",
            "screen_rotation",
            "theme_mode",
            "fold_state",
            "sensors",
        )
    val STATUSES = setOf("ok", "unavailable", "permission_denied")

    data class Field(
        val state: String,
        val value: JsonElement? = null,
    ) {
        val isOk: Boolean get() = state == "ok"

        fun toJson(): JsonObject =
            buildJsonObject {
                put("state", state)
                if (state == "ok" && value != null) put("value", value)
            }

        companion object {
            fun ok(value: Any): Field =
                Field(
                    "ok",
                    when (value) {
                        is Boolean -> JsonPrimitive(value)
                        is Number -> JsonPrimitive(value)
                        else -> JsonPrimitive(value.toString())
                    },
                )

            fun okJson(value: JsonElement): Field = Field("ok", value)

            fun unavailable() = Field("unavailable")

            fun permissionDenied() = Field("permission_denied")
        }
    }

    class FieldSet(
        val entries: Map<String, Field>,
    ) {
        val json: JsonObject by lazy {
            buildJsonObject {
                entries.forEach { (key, field) -> put(key, field.toJson()) }
            }
        }
        val jsonBytes: Int get() = json.toString().toByteArray(Charsets.UTF_8).size

        init {
            require(entries.keys.all { it in FIELD_NAMES })
            require(entries.size <= MAX_FIELDS)
            require(entries.values.all { it.state in STATUSES && (it.state != "ok" || it.value != null) })
            require(jsonBytes <= MAX_BYTES) { "context snapshot exceeds 1024 bytes" }
        }
    }

    enum class Reply { STORED, THROTTLED, SHED }

    fun report(
        api: PhoneDiaryApi,
        fields: FieldSet,
    ): Reply {
        val response = api.rpc("rpc_report_context_snapshot_v1", buildJsonObject { put("p_fields", fields.json) })
        return when {
            response["shed"]?.jsonPrimitive?.contentOrNull == "true" -> Reply.SHED
            response["throttled"]?.jsonPrimitive?.contentOrNull == "true" -> Reply.THROTTLED
            else -> Reply.STORED
        }
    }

    /** Small platform snapshot; unavailable is honest when an OEM omits a signal. */
    fun collect(context: Context): FieldSet {
        val battery = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val pct = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val fields = linkedMapOf<String, Field>()
        fields["battery_pct"] = if (pct in 0..100) Field.okJson(JsonPrimitive(pct)) else Field.unavailable()
        fields["is_charging"] = Field.unavailable()
        fields["battery_saver"] = Field.unavailable()
        fields["network_type"] = Field.unavailable()
        fields["dnd_mode"] =
            runCatching {
                val value = Settings.Global.getInt(context.contentResolver, "zen_mode")
                Field.okJson(JsonPrimitive(if (value == 0) "off" else "priority"))
            }.getOrDefault(Field.unavailable())
        fields["screen_rotation"] = Field.unavailable()
        fields["theme_mode"] = Field.unavailable()
        fields["fold_state"] = Field.unavailable()
        fields["sensors"] = Field.unavailable()
        return FieldSet(fields)
    }
}
