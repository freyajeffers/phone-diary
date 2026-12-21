package com.jeffers.phonediary.comms

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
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
 * Policy-gated, consent-gated, crisis-filtered SMS diary collector (v10.11 / API 33+).
 *
 * Hardening Applied (R9-AN-08 / R9-SM-01 / R10-ADV8-02 / R10-ADV8-06):
 * - Gated on PolicyStore + ConsentPreferences + !emergencyStopActive (`CollectionGate`).
 * - Composite `(DATE, _ID)` watermark persisted synchronously (`.commit()`) under lock on a background `HandlerThread`.
 * - Compile-time crisis shortcodes and numbers are silently dropped without a tip-off marker.
 * - Broadened bidirectional OTP redaction (both "code 123456" and "123456 is your code").
 */
object SmsLogCollector {
    private const val KEY_LAST_SMS_DATE_MS = "comms.sms.last_date_ms"
    private const val KEY_LAST_SMS_ID = "comms.sms.last_id"
    private const val MAX_BATCH = 100
    private val lock = Any()

    private val OTP_FORWARD =
        Regex(
            """\b(?:code|otp|pin|passcode|verification)\b[^\d]{0,16}\d{4,8}\b""",
            RegexOption.IGNORE_CASE,
        )
    private val OTP_REVERSE =
        Regex(
            """\b\d{4,8}\b[^\d]{0,24}\b(?:is your|verification|security|login|one-time|otp|code)\b""",
            RegexOption.IGNORE_CASE,
        )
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
            val wantMeta = mayCollect(context, "sms_metadata")
            val wantBody = mayCollect(context, "sms_text")
            if (!wantMeta) return 0
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return 0
            }

            val watermarks = CommsWatermarkStore.forContext(context)
            val lastDateMs =
                cursorValue(watermarks, KEY_LAST_SMS_DATE_MS, System.currentTimeMillis() - 15 * 60 * 1000L)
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
                    val idxType = cursor.getColumnIndexOrThrow(Telephony.Sms.TYPE)
                    val idxDate = cursor.getColumnIndexOrThrow(Telephony.Sms.DATE)
                    val idxBody = cursor.getColumnIndexOrThrow(Telephony.Sms.BODY)

                    while (cursor.moveToNext() && count < MAX_BATCH) {
                        val rowId = cursor.getLong(idxId)
                        val dateMs = cursor.getLong(idxDate)
                        val address = cursor.getString(idxAddress).orEmpty()

                        // Advance composite watermark even on silently-dropped crisis lines (zero tip-off marker).
                        watermark = advanceCommsWatermark(watermark.first, watermark.second, dateMs, rowId)
                        if (isCrisisAddress(address)) continue

                        store.append(
                            smsEvent(
                                dateMs = dateMs,
                                address = address,
                                type = cursor.getInt(idxType),
                                body = cursor.getString(idxBody).orEmpty(),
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

    /** The projection every SMS read uses; column indices come from it. */
    private val PROJECTION =
        arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.TYPE,
            Telephony.Sms.DATE,
            Telephony.Sms.BODY,
        )

    /** True when the policy requires the category, the parent opted in, and the gate allows it. */
    private fun mayCollect(
        context: Context,
        category: String,
    ): Boolean {
        val required = PolicyStore(context).requiredCategories()
        // Metadata is the carrier for message text: wanting text implies reading metadata.
        val needed =
            when (category) {
                "sms_metadata" -> "sms_metadata" in required || "sms_text" in required
                else -> category in required
            }
        return needed &&
            ConsentPreferences(context).categoryOptedIn(category) &&
            CollectionGate.allows(category)
    }

    /** One diary row for a single SMS, with the body redacted or omitted per policy. */
    private fun smsEvent(
        dateMs: Long,
        address: String,
        type: Int,
        body: String,
        wantBody: Boolean,
    ): DeviceEvent {
        val direction =
            when (type) {
                Telephony.Sms.MESSAGE_TYPE_INBOX -> "incoming"
                Telephony.Sms.MESSAGE_TYPE_SENT -> "outgoing"
                else -> "other"
            }
        val safeBody = if (wantBody) redactOtp(body).take(500) else null
        return DeviceEvent(
            eventId = UUID.randomUUID().toString(),
            eventType = if (wantBody) "SMS_MESSAGE" else "SMS_METADATA",
            observedAt = Instant.ofEpochMilli(dateMs).toString(),
            recordedAt = Instant.now().toString(),
            payload =
                buildJsonObject {
                    put("direction", direction)
                    put("address", address)
                    if (safeBody != null) put("text", safeBody)
                },
        )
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

    internal fun redactOtp(text: String): String =
        OTP_REVERSE.replace(OTP_FORWARD.replace(text, "[REDACTED_VERIFICATION_CODE]"), "[REDACTED_VERIFICATION_CODE]")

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
