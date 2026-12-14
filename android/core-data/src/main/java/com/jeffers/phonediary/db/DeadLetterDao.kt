package com.jeffers.phonediary.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/**
 * The bounded shelf of events the server refused (R12-A1-05).
 *
 * The queue's own DAO drains from the front; this one only ever appends and trims, because a
 * dead letter is evidence rather than work: nothing re-sends it, and nothing reads it on the
 * sync path. Keeping it a separate table is what lets it be capped without touching the queue's
 * ordering.
 */
@Dao
interface DeadLetterDao {
    /**
     * IGNORE rather than ABORT: the same row quarantined twice is the same row, and a second
     * isolation pass must not take the table down over it.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insert(row: DeadLetterRow): Long

    /**
     * Caps the shelf, dropping its oldest rows.
     *
     * One statement, for the same reason [EventDao.trimProtected] is one statement: a count
     * followed by a delete would be two looks at a table another writer may have moved between,
     * and the second look would be the one deciding what is lost.
     */
    @Query(
        "DELETE FROM dead_letters WHERE seq IN (" +
            "SELECT seq FROM dead_letters ORDER BY seq ASC " +
            "LIMIT (SELECT max(0, count(*) - :keep) FROM dead_letters))",
    )
    fun trim(keep: Int): Int

    @Query("SELECT * FROM dead_letters ORDER BY seq ASC")
    fun all(): List<DeadLetterRow>

    @Query("SELECT * FROM dead_letters ORDER BY seq DESC LIMIT :max")
    fun newest(max: Int): List<DeadLetterRow>

    @Query("SELECT COUNT(*) FROM dead_letters")
    fun count(): Int

    @Query("SELECT COUNT(*) FROM dead_letters WHERE security = 1")
    fun securityCount(): Int

    @Query("DELETE FROM dead_letters")
    fun clear()
}
