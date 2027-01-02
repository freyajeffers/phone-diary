package com.jeffers.phonediary.comms

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.os.Handler
import android.os.HandlerThread
import android.provider.Telephony
import androidx.core.content.ContextCompat
import com.jeffers.phonediary.consent.ConsentPreferences
import com.jeffers.phonediary.data.CollectionGate
import com.jeffers.phonediary.data.CollectionGateStore
import com.jeffers.phonediary.data.CommsWatermarkStore
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.EventStore
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.data.advanceCommsWatermark
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID

/**
 * Policy-gated, consent-gated, crisis-filtered SMS diary collector capturing unredacted message
 * bodies (when `sms_text` is consented) and full Android Telephony.Sms metadata (v10.11 / API 33+).
 *
 * Hardening Applied (R9-AN-08 / R9-SM-01 / R10-ADV8-02 / R10-ADV8-06):
 * - Gated on PolicyStore + ConsentPreferences + !emergencyStopActive (`CollectionGate`).
 * - Composite `(DATE, _ID)` watermark persisted synchronously (`.commit()`) under lock on a
 *   background `HandlerThread`.
 * - Compile-time crisis shortcodes and numbers are silently dropped without a tip-off marker.
 */
object SmsLogCollector {
    private const val KEY_LAST_SMS_DATE_MS = "comms.sms.last_date_ms"
    private const val INITIAL_LOOKBACK_MS = 7L * 24 * 60 * 60 * 1000L
    private const val KEY_LAST_SMS_ID = "comms.sms.last_id"
    private const val MAX_BATCH = 100
    private val lock = Any()

    private val CRISIS_NUMBERS =
        setOf(
            "911",
            "988",
            "741741",
            "88788",
            "678678",
            "18007997233",
            "8007997233",
            "18004224453",
            "8004224453",
            "18006564673",
            "8006564673",
            "18002738255",
            "8002738255",
        )

    fun collect(
        context: Context,
        emergencyStopActive: Boolean = false,
    ): Int =
        synchronized(lock) {
            if (emergencyStopActive || !CollectionGateStore.isOpen(context)) return 0
            val wantMeta = mayCollect(context, ConsentPreferences.CATEGORY_SMS_METADATA)
            val wantBody = mayCollect(context, ConsentPreferences.CATEGORY_SMS_TEXT)
            if (!wantMeta && !wantBody) return 0
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return 0
            }

            val watermarks = CommsWatermarkStore.forContext(context)
            val lastDateMs =
                cursorValue(watermarks, KEY_LAST_SMS_DATE_MS, System.currentTimeMillis() - INITIAL_LOOKBACK_MS)
            val lastId = cursorValue(watermarks, KEY_LAST_SMS_ID, -1L)
            var watermark = lastDateMs to lastId
            var count = 0

            context.contentResolver
                .query(
                    Telephony.Sms.CONTENT_URI,
                    PROJECTION,
                    "(${Telephony.Sms.DATE} > ?) OR (${Telephony.Sms.DATE} = ? AND ${Telephony.Sms._ID} > ?)",
                    arrayOf(lastDateMs.toString(), lastDateMs.toString(), lastId.toString()),
                    "${Telephony.Sms.DATE} ASC, ${Telephony.Sms._ID} ASC",
                )?.use { cursor ->
                    val store = EventStore(context)
                    val idxId = cursor.getColumnIndexOrThrow(Telephony.Sms._ID)
                    val idxAddress = cursor.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
                    val idxDate = cursor.getColumnIndexOrThrow(Telephony.Sms.DATE)

                    while (cursor.moveToNext() && count < MAX_BATCH) {
                        val rowId = cursor.getLong(idxId)
                        val dateMs = cursor.getLong(idxDate)
                        val address = cursor.getString(idxAddress).orEmpty()

                        // Advance composite watermark even on silently-dropped crisis lines (zero tip-off marker).
                        watermark = advanceCommsWatermark(watermark.first, watermark.second, dateMs, rowId)
                        if (isCrisisAddress(address)) continue

                        store.append(
                            smsEvent(
                                cursor = cursor,
                                rowId = rowId,
                                dateMs = dateMs,
                                address = address,
                                wantBody = wantBody,
                            ),
                        )
                        count++
                    }
                }

            if (watermark != (lastDateMs to lastId)) {
                watermarks.put(
                    mapOf(
                        KEY_LAST_SMS_DATE_MS to watermark.first.toString(),
                        KEY_LAST_SMS_ID to watermark.second.toString(),
                    ),
                )
            }
            count
        }

    /** The projection every SMS read uses; optional columns are read safely when present. */
    private val PROJECTION =
        arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.THREAD_ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.TYPE,
            Telephony.Sms.DATE,
            Telephony.Sms.DATE_SENT,
            Telephony.Sms.BODY,
            Telephony.Sms.READ,
            Telephony.Sms.SEEN,
            Telephony.Sms.STATUS,
            Telephony.Sms.SERVICE_CENTER,
            Telephony.Sms.SUBSCRIPTION_ID,
            Telephony.Sms.SUBJECT,
            Telephony.Sms.PROTOCOL,
            Telephony.Sms.LOCKED,
            Telephony.Sms.ERROR_CODE,
            Telephony.Sms.CREATOR,
        )

    /** True when the policy requires the category, the user opted in, and the gate allows it. */
    internal fun mayCollect(
        context: Context,
        category: String,
    ): Boolean {
        val required = PolicyStore(context).requiredCategories()
        val preferences = ConsentPreferences(context)
        val optedIn =
            when (category) {
                ConsentPreferences.CATEGORY_SMS_METADATA -> preferences.smsMetadataOptedIn()
                ConsentPreferences.CATEGORY_SMS_TEXT -> preferences.smsTextOptedIn()
                else -> preferences.categoryOptedIn(category)
            }
        // Metadata is the carrier for message text: wanting text implies reading metadata.
        val needed =
            when (category) {
                ConsentPreferences.CATEGORY_SMS_METADATA ->
                    ConsentPreferences.CATEGORY_SMS_METADATA in required ||
                        ConsentPreferences.CATEGORY_SMS_TEXT in required
                else -> category in required
            }
        return needed && optedIn && CollectionGate.allows(category)
    }

    /** One diary row for a single SMS, capturing unredacted body (when consented) and full metadata. */
    internal fun smsEvent(
        cursor: Cursor,
        rowId: Long,
        dateMs: Long,
        address: String,
        wantBody: Boolean,
    ): DeviceEvent {
        val type = cursor.getInt(cursor.getColumnIndexOrThrow(Telephony.Sms.TYPE))
        val body = cursor.optionalString(Telephony.Sms.BODY)
        val threadId = cursor.optionalLong(Telephony.Sms.THREAD_ID)
        val dateSentMs = cursor.optionalLong(Telephony.Sms.DATE_SENT)?.takeIf { it > 0L }
        val read = cursor.optionalInt(Telephony.Sms.READ)
        val seen = cursor.optionalInt(Telephony.Sms.SEEN)
        val status = cursor.optionalInt(Telephony.Sms.STATUS)
        val serviceCenter = cursor.optionalString(Telephony.Sms.SERVICE_CENTER)
        val subscriptionId = cursor.optionalInt(Telephony.Sms.SUBSCRIPTION_ID)
        val subject = cursor.optionalString(Telephony.Sms.SUBJECT)
        val protocol = cursor.optionalInt(Telephony.Sms.PROTOCOL)
        val locked = cursor.optionalInt(Telephony.Sms.LOCKED)
        val errorCode = cursor.optionalInt(Telephony.Sms.ERROR_CODE)
        val creator = cursor.optionalString(Telephony.Sms.CREATOR)

        return DeviceEvent(
            eventId = UUID.randomUUID().toString(),
            eventType = if (wantBody) "SMS_MESSAGE" else "SMS_METADATA",
            observedAt = Instant.ofEpochMilli(dateMs).toString(),
            recordedAt = Instant.now().toString(),
            payload =
                buildJsonObject {
                    put("message_kind", "sms")
                    put("message_id", rowId)
                    put("direction", directionLabel(type))
                    put("address", address)
                    if (wantBody && body != null) put("text", body)
                    threadId?.let { put("thread_id", it) }
                    dateSentMs?.let { put("date_sent", Instant.ofEpochMilli(it).toString()) }
                    read?.let { put("read", it != 0) }
                    seen?.let { put("seen", it != 0) }
                    status?.let { put("status", it) }
                    serviceCenter?.let { put("service_center", it) }
                    subscriptionId?.let { put("subscription_id", it) }
                    if (wantBody) subject?.let { put("subject", it) }
                    protocol?.let { put("protocol", it) }
                    locked?.let { put("locked", it != 0) }
                    errorCode?.let { put("error_code", it) }
                    creator?.let { put("creator", it) }
                },
        )
    }

    internal fun directionLabel(type: Int): String =
        when (type) {
            Telephony.Sms.MESSAGE_TYPE_INBOX -> "incoming"
            Telephony.Sms.MESSAGE_TYPE_SENT -> "outgoing"
            Telephony.Sms.MESSAGE_TYPE_DRAFT -> "draft"
            Telephony.Sms.MESSAGE_TYPE_OUTBOX -> "outbox"
            Telephony.Sms.MESSAGE_TYPE_FAILED -> "failed"
            Telephony.Sms.MESSAGE_TYPE_QUEUED -> "queued"
            else -> "other"
        }

    private fun cursorValue(
        store: CommsWatermarkStore,
        key: String,
        fallback: Long,
    ): Long = store.value(key)?.toLongOrNull() ?: fallback

    internal fun isCrisisAddress(raw: String): Boolean {
        val digits = raw.filter { it.isDigit() }
        return digits in CRISIS_NUMBERS
    }

    /** One live observer and the thread it posts on, so the caller can unregister both. */
    data class ObserverHandle(
        val observer: android.database.ContentObserver,
        val thread: HandlerThread,
    )

    /**
     * Registers the SMS observer when READ_SMS is held; null otherwise.
     *
     * A missing permission is a capability gap, not a crash: the sync-path collector still
     * runs each cycle, and the guard retries this registration on its next tick after the
     * permission is granted (R7-06).
     */
    fun registerObserver(context: Context): ObserverHandle? {
        val appCtx = context.applicationContext
        if (ContextCompat.checkSelfPermission(appCtx, Manifest.permission.READ_SMS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        val thread = HandlerThread("pd-sms-observer").apply { start() }
        val observer =
            object : android.database.ContentObserver(Handler(thread.looper)) {
                override fun onChange(selfChange: Boolean) {
                    runCatching {
                        collect(appCtx, emergencyStopActive = !CollectionGateStore.isOpen(appCtx))
                    }
                }
            }
        return runCatching {
            appCtx.contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, observer)
            ObserverHandle(observer, thread)
        }.getOrElse {
            thread.quitSafely()
            null
        }
    }
}
