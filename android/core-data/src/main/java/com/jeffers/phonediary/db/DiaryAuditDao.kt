package com.jeffers.phonediary.db

import androidx.room.Dao
import androidx.room.Query

/**
 * The read-only side of the store, for the Diary page's audit.
 *
 * A DAO of its own rather than more functions on [EventDao] and [LedgerDao]: those two are
 * at their detekt budget, and more to the point they are the queue's and the receipt's
 * *working* interfaces — append, drain, trim. This one only ever reads the whole table, and
 * keeping it separate is what lets the audit say "every row" without any writer's query
 * being able to reuse it for a page.
 *
 * Every query here is ordered by a primary key, so a report over the same database is the
 * same report byte for byte.
 */
@Dao
interface DiaryAuditDao {
    @Query("SELECT * FROM events ORDER BY seq ASC")
    fun events(): List<EventRow>

    /** The newest row's link, or null for an empty queue: where the next link chains from. */
    @Query("SELECT chain_hash FROM events ORDER BY seq DESC LIMIT 1")
    fun lastEventChain(): String?

    @Query("UPDATE events SET chain_hash = :link WHERE seq = :seq")
    fun setEventChain(
        seq: Long,
        link: String,
    )

    @Query("UPDATE events SET payload_sha256 = :digest WHERE seq = :seq")
    fun setEventPayloadHash(
        seq: Long,
        digest: String,
    )

    /** The stored link of the row just before [seq], or null when [seq] is the first row. */
    @Query("SELECT chain_hash FROM events WHERE seq < :seq ORDER BY seq DESC LIMIT 1")
    fun chainBefore(seq: Long): String?

    /** This row and every row after it, in order: the tail a content change has to re-link. */
    @Query("SELECT * FROM events WHERE seq >= :seq ORDER BY seq ASC")
    fun rowsFrom(seq: Long): List<EventRow>

    @Query("SELECT * FROM captures ORDER BY seq ASC")
    fun captures(): List<CaptureRow>

    @Query("SELECT * FROM dead_letters ORDER BY seq ASC")
    fun deadLetters(): List<DeadLetterRow>

    @Query("SELECT * FROM meta ORDER BY name ASC")
    fun meta(): List<MetaRow>

    @Query("SELECT * FROM policy ORDER BY id ASC")
    fun policies(): List<PolicyRow>
}
