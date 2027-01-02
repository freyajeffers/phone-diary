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
private const val LEFTOVER_MIN_AGE_MS = 60_000L

/**
 * Uploads one low-resolution WebP screenshot to Supabase Storage under the
 * authenticated device's `<family_id>/<device_id>/<event_id>.webp` prefix.
 *
 * Returns true on HTTP 2xx or duplicate-object responses so callers know the
 * object is present in Storage; returns false on other non-2xx responses
 * without throwing so screenshot upload failures never block structured diary
 * sync.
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
 * Best-effort upload of locally cached WebP screenshots.
 *
 * Screenshots referenced by [pending] `SCREEN_TEXT` events are uploaded now but
 * retained locally until the caller confirms event ingest via
 * [pruneUploadedScreenshots], so a sync outage longer than the server's orphan
 * grace period can still re-upload the screenshot on retry. Leftover cached
 * screenshots whose structured event is no longer in the full [EventStore]
 * queue (and is older than [LEFTOVER_MIN_AGE_MS] so in-flight captures cannot
 * race) are pruned once Storage accepts them.
 */
fun uploadPendingScreenshots(
    context: Context,
    api: PhoneDiaryApi,
    pending: List<DeviceEvent>,
): Set<String> {
    val store = ScreenScreenshotStore(context)
    val enrollment = runCatching { DeviceStore(context).load() }.getOrNull()
    val events = EventStore(context)
    return uploadPendingScreenshots(
        store = store,
        pending = pending,
        leftoverPathFor = { eventId ->
            enrollment?.let {
                ScreenScreenshotStore.storageObjectPath(it.familyId, it.deviceId, eventId)
            }
        },
        canDeleteLeftover = { eventId ->
            store.isOlderThan(eventId, LEFTOVER_MIN_AGE_MS) &&
                runCatching { events.peek().none { it.eventId == eventId } }.getOrDefault(false)
        },
        upload = { path, bytes -> api.uploadScreenScreenshot(path, bytes) },
    )
}

fun uploadPendingScreenshots(
    store: ScreenScreenshotStore,
    pending: List<DeviceEvent>,
    leftoverPathFor: (String) -> String?,
    canDeleteLeftover: (String) -> Boolean,
    upload: (String, ByteArray) -> Boolean,
): Set<String> {
    val pendingPaths = LinkedHashMap<String, String>()
    pending
        .asSequence()
        .filter { it.eventType == "SCREEN_TEXT" }
        .forEach { event ->
            val path = event.payload["screenshot_path"]?.jsonPrimitive?.contentOrNull
            if (!path.isNullOrBlank()) pendingPaths[event.eventId] = path
        }
    val uploadedPending = LinkedHashSet<String>()
    for ((eventId, path) in pendingPaths) {
        val bytes = store.readBytes(eventId) ?: continue
        val uploaded = runCatching { upload(path, bytes) }.getOrDefault(false)
        if (uploaded) uploadedPending.add(eventId)
    }
    for (eventId in store.listPendingEventIds()) {
        if (pendingPaths.containsKey(eventId)) continue
        val path = leftoverPathFor(eventId) ?: continue
        val bytes = store.readBytes(eventId) ?: continue
        val uploaded = runCatching { upload(path, bytes) }.getOrDefault(false)
        if (uploaded && canDeleteLeftover(eventId)) store.delete(eventId)
    }
    return uploadedPending
}

/**
 * Deletes locally cached screenshots after their corresponding structured
 * events have been acknowledged and removed from the pending sync queue.
 */
fun pruneUploadedScreenshots(
    context: Context,
    eventIds: Collection<String>,
) {
    if (eventIds.isEmpty()) return
    val store = ScreenScreenshotStore(context)
    for (eventId in eventIds) {
        store.delete(eventId)
    }
}
