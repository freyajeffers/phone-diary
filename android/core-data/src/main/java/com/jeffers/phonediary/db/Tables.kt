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
)

/** Small named facts about the database itself, such as which migrations have run. */
@Entity(tableName = "meta")
data class MetaRow(
    @PrimaryKey val name: String,
    val value: String,
)
