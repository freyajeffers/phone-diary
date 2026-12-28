package com.jeffers.phonediary.comms

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.os.Handler
import android.os.HandlerThread
import android.provider.CallLog
import androidx.core.content.ContextCompat
import com.jeffers.phonediary.consent.ConsentPreferences
import com.jeffers.phonediary.data.CollectionGate
import com.jeffers.phonediary.data.CollectionGateStore
import com.jeffers.phonediary.data.CommsWatermarkStore
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.EventStore
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.data.advanceCommsWatermark
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID

/**
 * Policy-gated, consent-gated, crisis-filtered call-log collector capturing unredacted numbers
 * and full Android CallLog metadata (v10.11 / API 33+).
 *
 * Hardening Applied (R9-AN-08 / R9-SM-01 / R10-ADV8-02 / R10-ADV8-06):
 * - Gated on PolicyStore + ConsentPreferences + !emergencyStopActive (`CollectionGate`).
 * - Composite `(DATE, _ID)` watermark persisted synchronously (`.commit()`) under lock on a
 *   background `HandlerThread`.
 * - Silently drops calls to emergency and crisis hotlines (911, 988, NDVH, Childhelp, RAINN).
 */
object CallLogCollector {
    private const val KEY_LAST_CALL_DATE_MS = "comms.call.last_date_ms"
    private const val KEY_LAST_CALL_ID = "comms.call.last_id"
    private const val MAX_BATCH = 100
    private val lock = Any()

    private val PROJECTION =
        arrayOf(
            CallLog.Calls._ID,
            CallLog.Calls.NUMBER,
            CallLog.Calls.TYPE,
            CallLog.Calls.DATE,
            CallLog.Calls.DURATION,
            CallLog.Calls.CACHED_NAME,
            CallLog.Calls.CACHED_NUMBER_TYPE,
            CallLog.Calls.CACHED_NUMBER_LABEL,
            CallLog.Calls.COUNTRY_ISO,
            CallLog.Calls.GEOCODED_LOCATION,
            CallLog.Calls.NUMBER_PRESENTATION,
            CallLog.Calls.FEATURES,
            CallLog.Calls.PHONE_ACCOUNT_ID,
            CallLog.Calls.IS_READ,
            CallLog.Calls.NEW,
            CallLog.Calls.VIA_NUMBER,
            CallLog.Calls.POST_DIAL_DIGITS,
        )

    fun collect(
        context: Context,
        emergencyStopActive: Boolean = false,
    ): Int =
        synchronized(lock) {
            if (emergencyStopActive || !CollectionGateStore.isOpen(context)) return 0
            val required = PolicyStore(context).requiredCategories()
            if (ConsentPreferences.CATEGORY_CALL_LOG !in required ||
                !ConsentPreferences(context).categoryOptedIn(ConsentPreferences.CATEGORY_CALL_LOG) ||
                !CollectionGate.allows(ConsentPreferences.CATEGORY_CALL_LOG)
            ) {
                return 0
            }
            val hasPermission =
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) ==
                    PackageManager.PERMISSION_GRANTED
            if (!hasPermission) {
                return 0
            }

            val watermarks = CommsWatermarkStore.forContext(context)
            val lastDateMs =
                cursorValue(watermarks, KEY_LAST_CALL_DATE_MS, System.currentTimeMillis() - 15 * 60 * 1000L)
            val lastId = cursorValue(watermarks, KEY_LAST_CALL_ID, -1L)
            var watermark = lastDateMs to lastId
            var count = 0

            context.contentResolver
                .query(
                    CallLog.Calls.CONTENT_URI,
                    PROJECTION,
                    "(${CallLog.Calls.DATE} > ?) OR (${CallLog.Calls.DATE} = ? AND ${CallLog.Calls._ID} > ?)",
                    arrayOf(lastDateMs.toString(), lastDateMs.toString(), lastId.toString()),
                    "${CallLog.Calls.DATE} ASC, ${CallLog.Calls._ID} ASC",
                )?.use { cursor ->
                    val store = EventStore(context)
                    val idxId = cursor.getColumnIndexOrThrow(CallLog.Calls._ID)
                    val idxNumber = cursor.getColumnIndexOrThrow(CallLog.Calls.NUMBER)
                    val idxDate = cursor.getColumnIndexOrThrow(CallLog.Calls.DATE)

                    while (cursor.moveToNext() && count < MAX_BATCH) {
                        val rowId = cursor.getLong(idxId)
                        val dateMs = cursor.getLong(idxDate)
                        val number = cursor.getString(idxNumber).orEmpty()

                        watermark = advanceCommsWatermark(watermark.first, watermark.second, dateMs, rowId)
                        if (SmsLogCollector.isCrisisAddress(number)) continue

                        store.append(buildCallEvent(cursor, rowId, dateMs, number))
                        count++
                    }
                }

            if (watermark != (lastDateMs to lastId)) {
                watermarks.put(
                    mapOf(
                        KEY_LAST_CALL_DATE_MS to watermark.first.toString(),
                        KEY_LAST_CALL_ID to watermark.second.toString(),
                    ),
                )
            }
            count
        }

    internal fun buildCallEvent(
        cursor: Cursor,
        rowId: Long,
        dateMs: Long,
        number: String,
    ): DeviceEvent {
        val type = cursor.getInt(cursor.getColumnIndexOrThrow(CallLog.Calls.TYPE))
        val duration = cursor.getLong(cursor.getColumnIndexOrThrow(CallLog.Calls.DURATION))
        val cachedName = cursor.optionalString(CallLog.Calls.CACHED_NAME)
        val cachedNumberType = cursor.optionalInt(CallLog.Calls.CACHED_NUMBER_TYPE)
        val cachedNumberLabel = cursor.optionalString(CallLog.Calls.CACHED_NUMBER_LABEL)
        val countryIso = cursor.optionalString(CallLog.Calls.COUNTRY_ISO)
        val geocodedLocation = cursor.optionalString(CallLog.Calls.GEOCODED_LOCATION)
        val presentation = cursor.optionalInt(CallLog.Calls.NUMBER_PRESENTATION)
        val featuresMask = cursor.optionalInt(CallLog.Calls.FEATURES)
        val phoneAccountId = cursor.optionalString(CallLog.Calls.PHONE_ACCOUNT_ID)
        val isRead = cursor.optionalInt(CallLog.Calls.IS_READ)
        val isNew = cursor.optionalInt(CallLog.Calls.NEW)
        val viaNumber = cursor.optionalString(CallLog.Calls.VIA_NUMBER)
        val postDialDigits = cursor.optionalString(CallLog.Calls.POST_DIAL_DIGITS)

        return DeviceEvent(
            eventId = UUID.randomUUID().toString(),
            eventType = "CALL_LOG",
            observedAt = Instant.ofEpochMilli(dateMs).toString(),
            recordedAt = Instant.now().toString(),
            payload =
                buildJsonObject {
                    put("call_id", rowId)
                    put("call_type", callTypeLabel(type))
                    put("number", number)
                    put("duration_seconds", duration)
                    cachedName?.let { put("cached_name", it) }
                    cachedNumberType?.let { put("cached_number_type", it) }
                    cachedNumberLabel?.let { put("cached_number_label", it) }
                    countryIso?.let { put("country_iso", it) }
                    geocodedLocation?.let { put("geocoded_location", it) }
                    presentation?.let { put("number_presentation", numberPresentationLabel(it)) }
                    featuresMask?.let { mask ->
                        put("features_mask", mask)
                        val flags = featureFlags(mask)
                        if (flags.isNotEmpty()) {
                            put("features", JsonArray(flags.map { JsonPrimitive(it) }))
                        }
                    }
                    phoneAccountId?.let { put("phone_account_id", it) }
                    isRead?.let { put("is_read", it != 0) }
                    isNew?.let { put("is_new", it != 0) }
                    viaNumber?.let { put("via_number", it) }
                    postDialDigits?.let { put("post_dial_digits", it) }
                },
        )
    }

    internal fun callTypeLabel(type: Int): String =
        when (type) {
            CallLog.Calls.INCOMING_TYPE -> "incoming"
            CallLog.Calls.OUTGOING_TYPE -> "outgoing"
            CallLog.Calls.MISSED_TYPE -> "missed"
            CallLog.Calls.VOICEMAIL_TYPE -> "voicemail"
            CallLog.Calls.REJECTED_TYPE -> "rejected"
            CallLog.Calls.BLOCKED_TYPE -> "blocked"
            CallLog.Calls.ANSWERED_EXTERNALLY_TYPE -> "answered_externally"
            else -> "other"
        }

    internal fun numberPresentationLabel(presentation: Int): String =
        when (presentation) {
            CallLog.Calls.PRESENTATION_ALLOWED -> "allowed"
            CallLog.Calls.PRESENTATION_RESTRICTED -> "restricted"
            CallLog.Calls.PRESENTATION_UNKNOWN -> "unknown"
            CallLog.Calls.PRESENTATION_PAYPHONE -> "payphone"
            CallLog.Calls.PRESENTATION_UNAVAILABLE -> "unavailable"
            else -> "unknown"
        }

    internal fun featureFlags(mask: Int): List<String> =
        buildList {
            if (mask and CallLog.Calls.FEATURES_VIDEO != 0) add("video")
            if (mask and CallLog.Calls.FEATURES_PULLED_EXTERNALLY != 0) add("pulled_externally")
            if (mask and CallLog.Calls.FEATURES_HD_CALLING != 0) add("hd_calling")
            if (mask and CallLog.Calls.FEATURES_WIFI != 0) add("wifi")
            if (mask and CallLog.Calls.FEATURES_RTT != 0) add("rtt")
        }

    private fun cursorValue(
        store: CommsWatermarkStore,
        key: String,
        fallback: Long,
    ): Long = store.value(key)?.toLongOrNull() ?: fallback

    data class ObserverHandle(
        val observer: android.database.ContentObserver,
        val thread: HandlerThread,
    )

    /** Registers the call-log observer when READ_CALL_LOG is held; null otherwise. */
    fun registerObserver(context: Context): ObserverHandle? {
        val appCtx = context.applicationContext
        if (ContextCompat.checkSelfPermission(appCtx, Manifest.permission.READ_CALL_LOG) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        val thread = HandlerThread("pd-calllog-observer").apply { start() }
        val observer =
            object : android.database.ContentObserver(Handler(thread.looper)) {
                override fun onChange(selfChange: Boolean) {
                    runCatching {
                        collect(appCtx, emergencyStopActive = !CollectionGateStore.isOpen(appCtx))
                    }
                }
            }
        return runCatching {
            appCtx.contentResolver.registerContentObserver(CallLog.Calls.CONTENT_URI, true, observer)
            ObserverHandle(observer, thread)
        }.getOrElse {
            thread.quitSafely()
            null
        }
    }
}

internal fun Cursor.optionalString(column: String): String? {
    val index = getColumnIndex(column)
    if (index < 0 || isNull(index)) return null
    return getString(index)?.takeIf { it.isNotBlank() }
}

internal fun Cursor.optionalInt(column: String): Int? {
    val index = getColumnIndex(column)
    if (index < 0 || isNull(index)) return null
    return getInt(index)
}

internal fun Cursor.optionalLong(column: String): Long? {
    val index = getColumnIndex(column)
    if (index < 0 || isNull(index)) return null
    return getLong(index)
}
