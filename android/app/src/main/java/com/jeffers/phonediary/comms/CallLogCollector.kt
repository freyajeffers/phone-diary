package com.jeffers.phonediary.comms

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID

/**
 * Policy-gated, consent-gated, crisis-filtered call-log metadata collector (v10.11 / API 33+).
 *
 * Hardening Applied (R9-AN-08 / R9-SM-01 / R10-ADV8-02 / R10-ADV8-06):
 * - Gated on PolicyStore + ConsentPreferences + !emergencyStopActive (`CollectionGate`).
 * - Composite `(DATE, _ID)` watermark persisted synchronously (`.commit()`) under lock on a background `HandlerThread`.
 * - Silently drops calls to emergency and crisis hotlines (911, 988, NDVH, Childhelp, RAINN).
 */
object CallLogCollector {
    private const val KEY_LAST_CALL_DATE_MS = "comms.call.last_date_ms"
    private const val KEY_LAST_CALL_ID = "comms.call.last_id"
    private const val MAX_BATCH = 100
    private val lock = Any()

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
            var maxDateMs = lastDateMs
            var maxId = lastId
            var count = 0

            val projection =
                arrayOf(
                    CallLog.Calls._ID,
                    CallLog.Calls.NUMBER,
                    CallLog.Calls.TYPE,
                    CallLog.Calls.DATE,
                    CallLog.Calls.DURATION,
                )

            context.contentResolver
                .query(
                    CallLog.Calls.CONTENT_URI,
                    projection,
                    "(${CallLog.Calls.DATE} > ?) OR (${CallLog.Calls.DATE} = ? AND ${CallLog.Calls._ID} > ?)",
                    arrayOf(lastDateMs.toString(), lastDateMs.toString(), lastId.toString()),
                    "${CallLog.Calls.DATE} ASC, ${CallLog.Calls._ID} ASC",
                )?.use { cursor ->
                    val store = EventStore(context)
                    val idxId = cursor.getColumnIndexOrThrow(CallLog.Calls._ID)
                    val idxNumber = cursor.getColumnIndexOrThrow(CallLog.Calls.NUMBER)
                    val idxType = cursor.getColumnIndexOrThrow(CallLog.Calls.TYPE)
                    val idxDate = cursor.getColumnIndexOrThrow(CallLog.Calls.DATE)
                    val idxDuration = cursor.getColumnIndexOrThrow(CallLog.Calls.DURATION)

                    while (cursor.moveToNext() && count < MAX_BATCH) {
                        val rowId = cursor.getLong(idxId)
                        val dateMs = cursor.getLong(idxDate)
                        val number = cursor.getString(idxNumber).orEmpty()

                        val advanced = advanceCommsWatermark(maxDateMs, maxId, dateMs, rowId)
                        maxDateMs = advanced.first
                        maxId = advanced.second
                        if (SmsLogCollector.isCrisisAddress(number)) continue

                        val callType =
                            when (cursor.getInt(idxType)) {
                                CallLog.Calls.INCOMING_TYPE -> "incoming"
                                CallLog.Calls.OUTGOING_TYPE -> "outgoing"
                                CallLog.Calls.MISSED_TYPE -> "missed"
                                CallLog.Calls.REJECTED_TYPE -> "rejected"
                                CallLog.Calls.BLOCKED_TYPE -> "blocked"
                                else -> "other"
                            }
                        val observed = Instant.ofEpochMilli(dateMs).toString()
                        val recorded = Instant.now().toString()
                        store.append(
                            DeviceEvent(
                                eventId = UUID.randomUUID().toString(),
                                eventType = "CALL_LOG",
                                observedAt = observed,
                                recordedAt = recorded,
                                payload =
                                    buildJsonObject {
                                        put("call_type", callType)
                                        put("number", number)
                                        put("duration_seconds", cursor.getLong(idxDuration))
                                    },
                            ),
                        )
                        count++
                    }
                }

            if (maxDateMs != lastDateMs || maxId != lastId) {
                watermarks.put(
                    mapOf(
                        KEY_LAST_CALL_DATE_MS to maxDateMs.toString(),
                        KEY_LAST_CALL_ID to maxId.toString(),
                    ),
                )
            }
            count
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
