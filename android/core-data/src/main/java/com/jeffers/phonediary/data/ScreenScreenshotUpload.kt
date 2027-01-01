package com.jeffers.phonediary.data

import android.content.Context
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HttpsURLConnection

private const val SCREENSHOT_BUCKET = "screen-screenshots"
private const val HTTP_OK_START = 200
private const val HTTP_OK_END = 299
private const val HTTP_BAD_REQUEST = 400
private const val HTTP_CONFLICT = 409

/**
 * Uploads one low-resolution WebP screenshot to Supabase Storage under the
 * authenticated device's `<family_id>/<device_id>/<event_id>.webp` prefix.
 *
 * Returns true on HTTP 2xx so callers can prune the local cache file; returns
 * false on non-2xx responses without throwing so screenshot upload failures
 * never block structured diary sync.
 */
fun PhoneDiaryApi.uploadScreenScreenshot(
    objectPath: String,
    webpBytes: ByteArray,
): Boolean {
    if (objectPath.isBlank() || webpBytes.isEmpty()) return false
    val token = requireSessionToken()
    val cleanBase = baseUrl.trimEnd('/')
    if (!allowCleartext && !cleanBase.startsWith("https://", ignoreCase = true)) {
        throw ApiException(ApiError.UNKNOWN, "cleartext screenshot upload refused")
    }
    val target = URL("$cleanBase/storage/v1/object/$SCREENSHOT_BUCKET/$objectPath")
    val connection =
        (target.openConnection() as? HttpURLConnection)
            ?: throw ApiException(ApiError.UNKNOWN, "backend did not provide an HTTP connection")
    if (target.protocol.equals("https", ignoreCase = true) && connection !is HttpsURLConnection) {
        throw ApiException(ApiError.UNKNOWN, "HTTPS backend did not provide an HttpsURLConnection")
    }
    return try {
        connection.requestMethod = "POST"
        connection.instanceFollowRedirects = false
        connection.instanceFollowRedirects = false
        connection.connectTimeout = timeoutMillis
        connection.readTimeout = timeoutMillis
        connection.doOutput = true
        connection.setRequestProperty("apikey", anonKey)
        connection.setRequestProperty("Authorization", "Bearer $token")
        connection.setRequestProperty("Content-Type", "image/webp")
        connection.setFixedLengthStreamingMode(webpBytes.size)
        connection.outputStream.use { out -> out.write(webpBytes) }
        val code = connection.responseCode
        code in HTTP_OK_START..HTTP_OK_END || code == HTTP_CONFLICT || isDuplicateStorageObject(connection, code)
    } finally {
        connection.disconnect()
    }
}

private fun isDuplicateStorageObject(
    connection: HttpURLConnection,
    code: Int,
): Boolean {
    if (code != HTTP_BAD_REQUEST) return false
    val body =
        runCatching {
            connection.errorStream?.bufferedReader()?.use { it.readText() }
        }.getOrNull() ?: return false
    return body.contains("Duplicate", ignoreCase = true) || body.contains("already exists", ignoreCase = true)
}

/**
 * Best-effort upload of all locally cached WebP screenshots, including both
 * screenshots referenced by pending SCREEN_TEXT events and any leftover files
 * whose structured event already synced while Storage was transiently unavailable.
 */
fun uploadPendingScreenshots(
    context: Context,
    api: PhoneDiaryApi,
    pending: List<DeviceEvent>,
) {
    val store = ScreenScreenshotStore(context)
    val pathsByEventId = LinkedHashMap<String, String>()
    pending
        .asSequence()
        .filter { it.eventType == "SCREEN_TEXT" }
        .forEach { event ->
            val path = event.payload["screenshot_path"]?.jsonPrimitive?.contentOrNull
            if (!path.isNullOrBlank()) pathsByEventId[event.eventId] = path
        }
    val enrollment = runCatching { DeviceStore(context).load() }.getOrNull()
    if (enrollment != null) {
        for (eventId in store.listPendingEventIds()) {
            if (!pathsByEventId.containsKey(eventId)) {
                val path =
                    ScreenScreenshotStore.storageObjectPath(
                        enrollment.familyId,
                        enrollment.deviceId,
                        eventId,
                    )
                if (path != null) pathsByEventId[eventId] = path
            }
        }
    }
    for ((eventId, path) in pathsByEventId) {
        val bytes = store.readBytes(eventId) ?: continue
        val uploaded = runCatching { api.uploadScreenScreenshot(path, bytes) }.getOrDefault(false)
        if (uploaded) store.delete(eventId)
    }
}
