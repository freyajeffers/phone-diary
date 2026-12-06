package com.jeffers.phonediary.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder

/**
 * The last request this device filed for one app, and what became of it.
 *
 * A denial produces no command — the family simply does not add time — so the block screen
 * can only tell "a parent said no" from "a parent has not answered yet" by reading the row
 * it wrote. The device may select its own requests (`time_requests_read` admits
 * `device_id = current_device_id()`), which is why this is a plain PostgREST read rather
 * than a new RPC.
 *
 * A function beside the client rather than on it because `PhoneDiaryApi` sits at Detekt's
 * twenty-five-function ceiling and this is one table read, not an endpoint the app speaks
 * in: the transport ([PhoneDiaryApi.request]) is the same one every other call uses.
 *
 * Null means the question could not be answered: no row, an unreadable body, or a phone
 * whose session cannot see the table. Every one of those leaves the screen on "Sent",
 * which is the truth it already had.
 */
internal fun PhoneDiaryApi.latestTimeRequestState(packageName: String): String? {
    val encoded = URLEncoder.encode(packageName, "UTF-8")
    val path =
        "/rest/v1/time_requests?select=state&package_name=eq.$encoded" +
            "&order=created_at.desc&limit=1"
    return runCatching {
        Json
            .parseToJsonElement(request("GET", path, null, requireSessionToken()))
            .jsonArray
            .firstOrNull()
            ?.jsonObject
            ?.get("state")
            ?.jsonPrimitive
            ?.contentOrNull
    }.getOrNull()
}
