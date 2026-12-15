package com.jeffers.phonediary.db

import androidx.room.Dao
import androidx.room.Query

/**
 * The conversation-shaped half of the queue (R6-05).
 *
 * It lives beside [EventDao] rather than inside it because that interface is at its detekt
 * budget of eleven functions, and a queue that grows one query per rule is how an interface
 * becomes a second schema. These two questions — "what is queued under this notification key"
 * and "drop the oldest of them" — are only ever asked together, in one transaction, by
 * `EventStore.appendOrReplace`.
 */
@Dao
interface ThreadDao {
    /** Every queued row for one conversation, oldest first. */
    @Query("SELECT * FROM events WHERE notification_key = :key ORDER BY seq ASC")
    fun rowsForKey(key: String): List<EventRow>

    /**
     * Drops the oldest rows for one conversation.
     *
     * A subquery rather than a seq list: the rows to drop are the same rows another writer
     * could have appended behind, and naming them by sequence number would delete by position
     * in a table that moved.
     */
    @Query(
        "DELETE FROM events WHERE seq IN (" +
            "SELECT seq FROM events WHERE notification_key = :key ORDER BY seq ASC LIMIT :count)",
    )
    fun deleteOldestForKey(
        key: String,
        count: Int,
    )
}
