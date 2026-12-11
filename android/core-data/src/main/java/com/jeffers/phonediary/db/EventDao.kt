package com.jeffers.phonediary.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/**
 * The upload queue.
 *
 * Ordering is the queue's whole contract: `seq` is monotonic, `oldest` reads from the
 * front, `deleteOldest` drains from the front, and [trim] drops from the front too —
 * a parent reading the diary cares about what just happened, so the newest events are
 * the ones that survive a full queue.
 */
@Dao
interface EventDao {
    /**
     * IGNORE rather than ABORT: the only duplicate expected is the same event imported
     * twice from a legacy file, and a repeated append must not take the queue down.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insert(row: EventRow): Long

    @Query("SELECT * FROM events ORDER BY seq ASC LIMIT :max")
    fun oldest(max: Int): List<EventRow>

    @Query("SELECT seq FROM events WHERE notification_key = :key ORDER BY seq ASC LIMIT 1")
    fun firstSeqForKey(key: String): Long?

    @Query("SELECT content_hash FROM events WHERE seq = :seq")
    fun contentHashAt(seq: Long): String?

    @Query(
        "UPDATE events SET payload = :payload, event_type = :eventType, content_hash = :contentHash " +
            "WHERE seq = :seq",
    )
    fun replace(
        seq: Long,
        eventType: String,
        contentHash: String?,
        payload: String,
    )

    @Query("DELETE FROM events WHERE seq IN (SELECT seq FROM events ORDER BY seq ASC LIMIT :count)")
    fun deleteOldest(count: Int)

    /**
     * The same drain, skipping the reserved lane (R6-01).
     *
     * Room has no way to express "oldest that is not one of these" as a predicate on the
     * outer DELETE, so the subquery carries it. @return how many rows actually went, which
     * is the number the overflow receipt reports — never the number the caller asked for.
     */
    @Query(
        "DELETE FROM events WHERE seq IN (" +
            "SELECT seq FROM events WHERE event_type NOT IN (:protectedTypes) " +
            "ORDER BY seq ASC LIMIT :count)",
    )
    fun deleteOldestExcept(
        count: Int,
        protectedTypes: List<String>,
    ): Int

    /** Drops the oldest protected rows, used only when the reserved lane is over its own cap. */
    @Query(
        "DELETE FROM events WHERE seq IN (" +
            "SELECT seq FROM events WHERE event_type IN (:protectedTypes) " +
            "ORDER BY seq ASC LIMIT :count)",
    )
    fun deleteOldestOf(
        count: Int,
        protectedTypes: List<String>,
    ): Int

    @Query("SELECT COUNT(*) FROM events WHERE event_type IN (:protectedTypes)")
    fun countOf(protectedTypes: List<String>): Int

    /**
     * Drops named events from the middle of the queue.
     *
     * `deleteOldest` can only drain a prefix, which is enough for a settled batch and not
     * enough for a poison pill: the event the server will never accept may sit anywhere,
     * and everything around it must survive.
     */
    @Query("DELETE FROM events WHERE event_id IN (:eventIds)")
    fun deleteByEventIds(eventIds: List<String>): Int

    @Query("DELETE FROM events WHERE seq NOT IN (SELECT seq FROM events ORDER BY seq DESC LIMIT :keep)")
    fun trim(keep: Int)

    @Query("SELECT COUNT(*) FROM events")
    fun count(): Int

    @Query("DELETE FROM events")
    fun clear()
}
