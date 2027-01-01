package com.jeffers.phonediary.comms

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.provider.Telephony
import androidx.core.content.ContextCompat
import com.jeffers.phonediary.data.CollectionGateStore
import com.jeffers.phonediary.data.CommsWatermarkStore
import com.jeffers.phonediary.data.DeviceEvent
import com.jeffers.phonediary.data.EventStore
import com.jeffers.phonediary.data.advanceCommsWatermark
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID

/**
 * Policy-gated, consent-gated, crisis-filtered MMS diary collector capturing unredacted message
 * bodies (when `sms_text` is consented), all participants (from/to/cc/bcc), and full attachment
 * and header metadata from Android's `Telephony.Mms` provider (API 33+).
 *
 * `Telephony.Mms.DATE` is stored in Unix seconds rather than milliseconds, so the composite
 * watermark `(DATE, _ID)` tracks seconds and converts to milliseconds for `observedAt`.
 */
object MmsLogCollector {
    private const val KEY_LAST_MMS_DATE_SEC = "comms.mms.last_date_sec"
    private const val INITIAL_LOOKBACK_SEC = 7L * 24 * 60 * 60L
    private const val KEY_LAST_MMS_ID = "comms.mms.last_id"
    private const val MAX_BATCH = 100
    private const val ADDR_TYPE_BCC = 129
    private const val ADDR_TYPE_CC = 130
    private const val ADDR_TYPE_FROM = 137
    private const val ADDR_TYPE_TO = 151
    private const val INSERT_ADDRESS_TOKEN = "insert-address-token"
    private const val PERSISTENCE_GRACE_SECONDS = 30L
    private const val MIB_US_ASCII = 3
    private const val MIB_ISO_8859_1 = 4
    private const val MIB_UTF_8 = 106
    private const val MIB_UCS2 = 1000
    private const val MIB_UTF_16BE = 1013
    private const val MIB_UTF_16LE = 1014
    private const val MIB_UTF_16 = 1015
    internal val TERMINAL_MESSAGE_BOXES =
        setOf(
            Telephony.Mms.MESSAGE_BOX_INBOX,
            Telephony.Mms.MESSAGE_BOX_SENT,
            Telephony.Mms.MESSAGE_BOX_FAILED,
        )
    internal val TERMINAL_BOX_SELECTION =
        "${Telephony.Mms.MESSAGE_BOX} IN (${TERMINAL_MESSAGE_BOXES.joinToString(",")})"
    private val lock = Any()

    data class Participants(
        val from: String?,
        val to: List<String>,
        val cc: List<String>,
        val bcc: List<String>,
    ) {
        fun all(): List<String> =
            buildList {
                from?.let(::add)
                addAll(to)
                addAll(cc)
                addAll(bcc)
            }
    }

    data class AttachmentMeta(
        val contentType: String,
        val name: String? = null,
        val filename: String? = null,
        val contentId: String? = null,
        val charset: Int? = null,
        val sizeBytes: Long? = null,
    )

    data class PartsSummary(
        val textBody: String?,
        val attachments: List<AttachmentMeta>,
        val hasParts: Boolean = textBody != null || attachments.isNotEmpty(),
    )

    private val PROJECTION =
        arrayOf(
            Telephony.Mms._ID,
            Telephony.Mms.THREAD_ID,
            Telephony.Mms.DATE,
            Telephony.Mms.DATE_SENT,
            Telephony.Mms.MESSAGE_BOX,
            Telephony.Mms.SUBJECT,
            Telephony.Mms.SUBJECT_CHARSET,
            Telephony.Mms.CONTENT_TYPE,
            Telephony.Mms.MESSAGE_SIZE,
            Telephony.Mms.MESSAGE_ID,
            Telephony.Mms.TRANSACTION_ID,
            Telephony.Mms.READ,
            Telephony.Mms.SEEN,
            Telephony.Mms.LOCKED,
            Telephony.Mms.SUBSCRIPTION_ID,
            Telephony.Mms.CREATOR,
            Telephony.Mms.TEXT_ONLY,
        )

    fun collect(
        context: Context,
        emergencyStopActive: Boolean = false,
    ): Int =
        synchronized(lock) {
            if (emergencyStopActive || !CollectionGateStore.isOpen(context)) return 0
            val wantMeta = SmsLogCollector.mayCollect(context, "sms_metadata")
            val wantBody = SmsLogCollector.mayCollect(context, "sms_text")
            if (!wantMeta && !wantBody) return 0
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return 0
            }

            val watermarks = CommsWatermarkStore.forContext(context)
            val nowSec = System.currentTimeMillis() / 1000L
            val fallbackSec = nowSec - INITIAL_LOOKBACK_SEC
            val lastDateSec = cursorValue(watermarks, KEY_LAST_MMS_DATE_SEC, fallbackSec)
            val lastId = cursorValue(watermarks, KEY_LAST_MMS_ID, -1L)
            var watermark = lastDateSec to lastId
            var count = 0

            val selection =
                "($TERMINAL_BOX_SELECTION) AND " +
                    "((${Telephony.Mms.DATE} > ?) OR (${Telephony.Mms.DATE} = ? AND ${Telephony.Mms._ID} > ?))"
            context.contentResolver
                .query(
                    Telephony.Mms.CONTENT_URI,
                    PROJECTION,
                    selection,
                    arrayOf(lastDateSec.toString(), lastDateSec.toString(), lastId.toString()),
                    "${Telephony.Mms.DATE} ASC, ${Telephony.Mms._ID} ASC",
                )?.use { cursor ->
                    val store = EventStore(context)
                    val idxId = cursor.getColumnIndexOrThrow(Telephony.Mms._ID)
                    val idxDate = cursor.getColumnIndexOrThrow(Telephony.Mms.DATE)

                    var keepGoing = true
                    while (keepGoing && cursor.moveToNext() && count < MAX_BATCH) {
                        val rowId = cursor.getLong(idxId)
                        val dateSec = cursor.getLong(idxDate)
                        val participants =
                            readAddresses(context, rowId)?.takeUnless {
                                shouldDeferIncompleteRow(dateSec, nowSec, it.all().isNotEmpty(), hasParts = true)
                            }
                        val isCrisis = participants?.all()?.any(SmsLogCollector::isCrisisAddress) == true
                        val parts =
                            if (participants != null && !isCrisis) {
                                readParts(context, rowId, wantBody)?.takeUnless {
                                    shouldDeferIncompleteRow(dateSec, nowSec, hasAddresses = true, it.hasParts)
                                }
                            } else {
                                null
                            }
                        when {
                            participants == null -> keepGoing = false
                            isCrisis ->
                                watermark = advanceCommsWatermark(watermark.first, watermark.second, dateSec, rowId)
                            parts == null -> keepGoing = false
                            else -> {
                                store.append(mmsEvent(cursor, rowId, dateSec, participants, parts, wantBody))
                                watermark = advanceCommsWatermark(watermark.first, watermark.second, dateSec, rowId)
                                count++
                            }
                        }
                    }
                }

            if (watermark != (lastDateSec to lastId)) {
                watermarks.put(
                    mapOf(
                        KEY_LAST_MMS_DATE_SEC to watermark.first.toString(),
                        KEY_LAST_MMS_ID to watermark.second.toString(),
                    ),
                )
            }
            count
        }

    internal fun readAddresses(
        context: Context,
        mmsId: Long,
    ): Participants? {
        val uri = Uri.parse("content://mms/$mmsId/addr")
        return runCatching {
            val cursor =
                context.contentResolver.query(uri, arrayOf("address", "type"), null, null, null)
                    ?: return@runCatching null
            cursor.use { c ->
                val idxAddr = c.getColumnIndex("address")
                val idxType = c.getColumnIndex("type")
                if (idxAddr < 0 || idxType < 0) return@use null
                var from: String? = null
                val to = mutableListOf<String>()
                val cc = mutableListOf<String>()
                val bcc = mutableListOf<String>()
                while (c.moveToNext()) {
                    val addr = c.getString(idxAddr)?.trim().orEmpty()
                    if (addr.isEmpty() || addr.equals(INSERT_ADDRESS_TOKEN, ignoreCase = true)) continue
                    when (c.getInt(idxType)) {
                        ADDR_TYPE_FROM -> if (from == null) from = addr
                        ADDR_TYPE_TO -> to.add(addr)
                        ADDR_TYPE_CC -> cc.add(addr)
                        ADDR_TYPE_BCC -> bcc.add(addr)
                    }
                }
                Participants(from = from, to = to, cc = cc, bcc = bcc)
            }
        }.getOrNull()
    }

    internal fun readParts(
        context: Context,
        mmsId: Long,
        wantBody: Boolean,
    ): PartsSummary? {
        val uri = Uri.parse("content://mms/$mmsId/part")
        val projection = arrayOf("_id", "ct", "name", "fn", "cid", "chset", "text", "_data")
        return runCatching {
            val cursor =
                context.contentResolver.query(uri, projection, null, null, null)
                    ?: return@runCatching null
            cursor.use { c ->
                val texts = mutableListOf<String>()
                val attachments = mutableListOf<AttachmentMeta>()
                var sawPart = false
                while (c.moveToNext()) {
                    sawPart = true
                    val partId = c.optionalLong("_id")
                    val contentType = c.optionalString("ct") ?: continue
                    if (contentType.equals("application/smil", ignoreCase = true)) continue

                    if (contentType.equals("text/plain", ignoreCase = true)) {
                        if (wantBody) {
                            val textIdx = c.getColumnIndex("text")
                            val hasInlineText = textIdx >= 0 && !c.isNull(textIdx)
                            val hasDataFile = c.optionalString("_data") != null
                            val resolved =
                                when {
                                    hasInlineText -> c.getString(textIdx)?.takeIf { it.isNotBlank() }
                                    hasDataFile && partId != null -> {
                                        val stream =
                                            context.contentResolver
                                                .openInputStream(Uri.parse("content://mms/part/$partId"))
                                                ?: return@use null
                                        stream.bufferedReader().use { it.readText() }.takeIf { it.isNotBlank() }
                                    }
                                    else -> null
                                }
                            resolved?.let(texts::add)
                        }
                    } else {
                        val sizeBytes =
                            partId?.let { id ->
                                runCatching {
                                    context.contentResolver
                                        .openAssetFileDescriptor(Uri.parse("content://mms/part/$id"), "r")
                                        ?.use { afd -> afd.length.takeIf { it >= 0L } }
                                }.getOrNull()
                            }
                        attachments.add(
                            AttachmentMeta(
                                contentType = contentType,
                                name = c.optionalString("name"),
                                filename = c.optionalString("fn"),
                                contentId = c.optionalString("cid"),
                                charset = c.optionalInt("chset"),
                                sizeBytes = sizeBytes,
                            ),
                        )
                    }
                }
                PartsSummary(
                    textBody = texts.takeIf { it.isNotEmpty() }?.joinToString("\n"),
                    attachments = attachments,
                    hasParts = sawPart,
                )
            }
        }.getOrNull()
    }

    internal fun mmsEvent(
        cursor: Cursor,
        rowId: Long,
        dateSec: Long,
        participants: Participants,
        parts: PartsSummary,
        wantBody: Boolean,
    ): DeviceEvent {
        val box = cursor.optionalInt(Telephony.Mms.MESSAGE_BOX) ?: Telephony.Mms.MESSAGE_BOX_ALL
        val direction = directionLabel(box)
        val threadId = cursor.optionalLong(Telephony.Mms.THREAD_ID)
        val isGroup = (participants.to + participants.cc + participants.bcc).distinct().size > 1
        val address = primaryAddress(direction, participants, threadId)
        return DeviceEvent(
            eventId = UUID.randomUUID().toString(),
            eventType = if (wantBody) "MMS_MESSAGE" else "MMS_METADATA",
            observedAt = Instant.ofEpochMilli(dateSec * 1000L).toString(),
            recordedAt = Instant.now().toString(),
            payload =
                buildJsonObject {
                    put("message_kind", "mms")
                    put("message_id", rowId)
                    put("direction", direction)
                    put("address", address)
                    if (wantBody && parts.textBody != null) put("text", parts.textBody)
                    participants.from?.let { put("from", it) }
                    if (participants.to.isNotEmpty()) {
                        put("to", JsonArray(participants.to.map(::JsonPrimitive)))
                    }
                    if (participants.cc.isNotEmpty()) {
                        put("cc", JsonArray(participants.cc.map(::JsonPrimitive)))
                    }
                    if (participants.bcc.isNotEmpty()) {
                        put("bcc", JsonArray(participants.bcc.map(::JsonPrimitive)))
                    }
                    if (parts.attachments.isNotEmpty()) {
                        put("attachments", JsonArray(parts.attachments.map(::attachmentJson)))
                    }
                    if (isGroup) put("is_group", true)
                    threadId?.let { put("thread_id", it) }
                    putMmsCursorMetadata(cursor, wantBody)
                },
        )
    }

    internal fun shouldDeferIncompleteRow(
        dateSec: Long,
        nowSec: Long,
        hasAddresses: Boolean,
        hasParts: Boolean,
    ): Boolean = (!hasAddresses || !hasParts) && (nowSec - dateSec) < PERSISTENCE_GRACE_SECONDS

    internal fun decodeMmsSubject(
        rawSubject: String?,
        charsetMibEnum: Int?,
    ): String? {
        if (rawSubject.isNullOrEmpty()) return null
        val charset =
            when (charsetMibEnum) {
                MIB_UTF_8 -> Charsets.UTF_8
                MIB_US_ASCII -> Charsets.US_ASCII
                MIB_UCS2, MIB_UTF_16BE -> Charsets.UTF_16BE
                MIB_UTF_16LE -> Charsets.UTF_16LE
                MIB_UTF_16 -> Charsets.UTF_16
                MIB_ISO_8859_1, null -> return rawSubject
                else -> return rawSubject
            }
        return String(rawSubject.toByteArray(Charsets.ISO_8859_1), charset)
    }

    internal fun directionLabel(box: Int): String =
        when (box) {
            Telephony.Mms.MESSAGE_BOX_INBOX -> "incoming"
            Telephony.Mms.MESSAGE_BOX_SENT -> "outgoing"
            Telephony.Mms.MESSAGE_BOX_DRAFTS -> "draft"
            Telephony.Mms.MESSAGE_BOX_OUTBOX -> "outbox"
            Telephony.Mms.MESSAGE_BOX_FAILED -> "failed"
            else -> "other"
        }

    internal fun primaryAddress(
        direction: String,
        participants: Participants,
        threadId: Long? = null,
    ): String {
        val outgoingRecipients = (participants.to + participants.cc + participants.bcc).distinct()
        if (outgoingRecipients.size > 1 && threadId != null) {
            return "thread:$threadId"
        }
        val sortedRecipients = outgoingRecipients.sorted().joinToString(", ")
        return when (direction) {
            "incoming" -> participants.from ?: sortedRecipients
            else -> sortedRecipients.ifEmpty { participants.from.orEmpty() }
        }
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

    /** Registers the MMS observer when READ_SMS is held; null otherwise. */
    fun registerObserver(context: Context): ObserverHandle? {
        val appCtx = context.applicationContext
        if (ContextCompat.checkSelfPermission(appCtx, Manifest.permission.READ_SMS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        val thread = HandlerThread("pd-mms-observer").apply { start() }
        val observer =
            object : android.database.ContentObserver(Handler(thread.looper)) {
                override fun onChange(selfChange: Boolean) {
                    runCatching {
                        collect(appCtx, emergencyStopActive = !CollectionGateStore.isOpen(appCtx))
                    }
                }
            }
        return runCatching {
            appCtx.contentResolver.registerContentObserver(Telephony.Mms.CONTENT_URI, true, observer)
            ObserverHandle(observer, thread)
        }.getOrElse {
            thread.quitSafely()
            null
        }
    }
}

private fun attachmentJson(meta: MmsLogCollector.AttachmentMeta): JsonObject =
    buildJsonObject {
        put("content_type", meta.contentType)
        meta.name?.let { put("name", it) }
        meta.filename?.let { put("filename", it) }
        meta.contentId?.let { put("content_id", it) }
        meta.charset?.let { put("charset", it) }
        meta.sizeBytes?.let { put("size_bytes", it) }
    }

private fun JsonObjectBuilder.putMmsCursorMetadata(
    cursor: Cursor,
    wantBody: Boolean,
) {
    val dateSentSec = cursor.optionalLong(Telephony.Mms.DATE_SENT)
    if (dateSentSec != null && dateSentSec > 0L) {
        put("date_sent", Instant.ofEpochMilli(dateSentSec * 1000L).toString())
    }
    if (wantBody) {
        MmsLogCollector
            .decodeMmsSubject(
                cursor.optionalString(Telephony.Mms.SUBJECT),
                cursor.optionalInt(Telephony.Mms.SUBJECT_CHARSET),
            )?.let { put("subject", it) }
    }
    cursor.optionalString(Telephony.Mms.CONTENT_TYPE)?.let { put("content_type", it) }
    cursor.optionalLong(Telephony.Mms.MESSAGE_SIZE)?.let { put("message_size", it) }
    cursor.optionalString(Telephony.Mms.MESSAGE_ID)?.let { put("mms_message_id", it) }
    cursor.optionalString(Telephony.Mms.TRANSACTION_ID)?.let { put("transaction_id", it) }
    cursor.optionalInt(Telephony.Mms.READ)?.let { put("read", it != 0) }
    cursor.optionalInt(Telephony.Mms.SEEN)?.let { put("seen", it != 0) }
    cursor.optionalInt(Telephony.Mms.LOCKED)?.let { put("locked", it != 0) }
    cursor.optionalInt(Telephony.Mms.SUBSCRIPTION_ID)?.let { put("subscription_id", it) }
    cursor.optionalString(Telephony.Mms.CREATOR)?.let { put("creator", it) }
    cursor.optionalInt(Telephony.Mms.TEXT_ONLY)?.let { put("text_only", it != 0) }
}
