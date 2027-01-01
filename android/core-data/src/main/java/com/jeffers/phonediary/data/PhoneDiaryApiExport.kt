package com.jeffers.phonediary.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import java.time.Instant

private val exportJson = Json { ignoreUnknownKeys = true }

/**
 * Fetches one keyset-paginated page of live and archived diary events for the
 * enrolled device via `rpc_export_device_events_v2`.
 */
fun PhoneDiaryApi.exportDeviceEventsPage(
    from: Instant,
    to: Instant,
    limit: Int = DiaryExport.MAX_LIMIT,
    afterObservedAt: String? = null,
    afterEventId: String? = null,
): List<ExportRow> {
    val result =
        rpc(
            "rpc_export_device_events_v2",
            buildJsonObject {
                put("p_from", from.toString())
                put("p_to", to.toString())
                put("p_limit", limit)
                if (afterObservedAt != null && afterEventId != null) {
                    put("p_after_observed_at", afterObservedAt)
                    put("p_after_event_id", afterEventId)
                }
            },
        )
    return result["rows"]?.jsonArray?.map { element ->
        exportJson.decodeFromJsonElement(ExportRow.serializer(), element)
    } ?: emptyList()
}
