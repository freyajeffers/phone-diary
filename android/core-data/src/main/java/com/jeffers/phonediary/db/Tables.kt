package com.jeffers.phonediary.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One queued event, kept as the exact JSON the wire uses.
 *
 * [payload] is the encoded `DeviceEvent`, not a column per field: the queue is drained
 * by re-encoding the same object that was collected, so a column-per-field table would
 * have to keep two shapes in step. What the extra columns buy is what SQL can answer
 * without parsing — the notification key a re-post replaces, and the content hash that
 * decides whether the re-post is actually different.
 *
 * [eventId] is unique, which is what makes the legacy import idempotent: importing the
 * same file twice cannot duplicate a row.
 */
@Entity(
    tableName = "events",
    indices = [
        Index(value = ["event_id"], unique = true),
        Index(value = ["notification_key"]),
    ],
)
data class EventRow(
    @PrimaryKey(autoGenerate = true) val seq: Long = 0,
    @ColumnInfo(name = "event_id") val eventId: String,
    @ColumnInfo(name = "event_type") val eventType: String,
    @ColumnInfo(name = "notification_key") val notificationKey: String?,
    @ColumnInfo(name = "content_hash") val contentHash: String?,
    val payload: String,
    /**
     * SHA-256 of [payload], written with the row and rewritten whenever the payload is.
     *
     * [contentHash] cannot serve this purpose: it is the *collector's* digest of the content it
     * captured (a 16-hex prefix for a notification, a hash over text plus snapshot for a screen),
     * so it is not a hash of the text this table stores and cannot be recomputed from the row.
     * This one is exactly `sha256(payload)`, which is what makes it checkable long after the
     * fact by anyone holding the row. Null for a row written before the column existed.
     */
    @ColumnInfo(name = "payload_sha256") val payloadSha256: String? = null,
    /**
     * This row's place in the queue's chain: `sha256(previous link | seq | event_id)`.
     *
     * The chain covers identity, not content, on purpose. A notification update legitimately
     * rewrites the payload of a queued row in place ([EventDao.replace]) and the rows after it
     * were chained over the row as it was, so a chain over the payload would break on every
     * ordinary chat message. Identity does not change under that update, so the chain answers
     * the question it can answer exactly: was a row removed, duplicated, reordered or renamed?
     * Content is [payloadSha256]'s question. Null for a row written before the column existed.
     */
    @ColumnInfo(name = "chain_hash") val chainHash: String? = null,
)

/**
 * The single row the current signed policy lives in.
 *
 * `id` is pinned to 1 so a second row is impossible: two policies would mean the phone
 * might enforce the wrong one depending on row order, and "which policy is in force" has
 * one answer.
 */
@Entity(tableName = "policy")
data class PolicyRow(
    @PrimaryKey val id: Int = SINGLE_POLICY,
    val revision: Int,
    @ColumnInfo(name = "key_id") val keyId: String,
    @ColumnInfo(name = "signing_key_pem") val signingKeyPem: String,
    val canonical: String,
    val body: String,
    @ColumnInfo(name = "applied_at") val appliedAt: Long,
    /**
     * The envelope the signature was made over, base64, exactly as it arrived.
     *
     * Kept so the signature can be checked again later instead of taken on trust from the
     * fact that it was checked once: `PolicyAcceptance` verifies before storing, and the
     * Diary audit re-verifies the stored bytes against the compiled pin. Null for a policy
     * stored before this column existed, or one that came through the retired v1 shape
     * (which signs the body text itself).
     */
    @ColumnInfo(name = "signed_payload") val signedPayload: String? = null,
    /** Base64 Ed25519 signature over [signedPayload] (v2) or over [canonical] (v1). */
    val signature: String? = null,
    /** 1 or 2, the shape the signature was made in; 0 when the row predates the columns. */
    @ColumnInfo(name = "envelope_version") val envelopeVersion: Int = 0,
) {
    companion object {
        const val SINGLE_POLICY = 1
    }
}

/**
 * One line of the phone's own receipt, kept beside the queue it describes.
 *
 * The label is text (an app name, "Approximate location"), never captured content; see
 * `CaptureLog` for why the receipt deliberately does not duplicate the diary.
 */
@Entity(tableName = "captures", indices = [Index(value = ["recorded_at"])])
data class CaptureRow(
    @PrimaryKey(autoGenerate = true) val seq: Long = 0,
    @ColumnInfo(name = "recorded_at") val recordedAt: Long,
    val type: String,
    val label: String,
    /**
     * SHA-256 over the row's own fields, joined by U+0000: `recorded_at`, `type`, `label`.
     *
     * The receipt has no other stored digest, so this is what makes a line checkable long
     * after it was written: a label edited in the file no longer matches. Null for a row
     * written before the column existed.
     */
    @ColumnInfo(name = "digest") val digest: String? = null,
)

/** Small named facts about the database itself, such as which migrations have run. */
@Entity(tableName = "meta")
data class MetaRow(
    @PrimaryKey val name: String,
    val value: String,
)

/**
 * One event the server refused, kept instead of deleted (R12-A1-05).
 *
 * A poison pill is a row the server will never accept — a malformed id, an unparseable
 * timestamp — and it blocks every batch behind it. It cannot stay in the queue, so the choice
 * is between deleting it and setting it aside. Deleting it silently lost a row of the diary
 * with nothing to show for it; this table is the other answer: the phone keeps what the server
 * would not take, bounded so the table can never fill the disk, and the queue carries a signed
 * receipt naming what went.
 *
 * [security] marks a row whose type is a governance event (a limit, a break-glass redemption,
 * an emergency stop). Those are the rows a parent reads to answer "did the phone do what it was
 * told", so a reader is told when one of them is in here rather than seeing them mixed in with
 * a rejected notification.
 */
@Entity(
    tableName = "dead_letters",
    indices = [
        Index(value = ["event_id"], unique = true),
        Index(value = ["quarantined_at"]),
    ],
)
data class DeadLetterRow(
    @PrimaryKey(autoGenerate = true) val seq: Long = 0,
    @ColumnInfo(name = "event_id") val eventId: String,
    @ColumnInfo(name = "event_type") val eventType: String,
    @ColumnInfo(name = "observed_at") val observedAt: String,
    @ColumnInfo(name = "local_seq") val localSeq: Long?,
    @ColumnInfo(name = "quarantined_at") val quarantinedAt: Long,
    val security: Int,
    val payload: String,
    /** SHA-256 of [payload] as stored, so a copy edited on the shelf is visible. */
    @ColumnInfo(name = "payload_sha256") val payloadSha256: String? = null,
)
