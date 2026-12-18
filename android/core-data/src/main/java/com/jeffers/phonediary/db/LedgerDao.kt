package com.jeffers.phonediary.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/**
 * The child's receipt ledger: what kind of thing was recorded, when, and for which app.
 *
 * Ordering is newest-first, matching the screen that reads it. [trim] keeps the newest
 * entries, and [deleteOlderThan] enforces the retention window, so the receipt can never
 * grow without bound on a phone that is never opened.
 */
@Dao
interface LedgerDao {
    @Insert
    fun insert(row: CaptureRow): Long

    @Query("SELECT * FROM captures ORDER BY recorded_at DESC, seq DESC")
    fun newestFirst(): List<CaptureRow>

    @Query("DELETE FROM captures WHERE recorded_at < :cutoff")
    fun deleteOlderThan(cutoff: Long)

    @Query(
        "DELETE FROM captures WHERE seq NOT IN " +
            "(SELECT seq FROM captures ORDER BY recorded_at DESC, seq DESC LIMIT :keep)",
    )
    fun trim(keep: Int)

    @Query("SELECT COUNT(*) FROM captures")
    fun count(): Int

    @Query("DELETE FROM captures")
    fun clear()
}

/** Bookkeeping about the database itself; currently which migrations have run. */
@Dao
interface MetaDao {
    @Query("SELECT value FROM meta WHERE name = :name")
    fun value(name: String): String?

    @Query("DELETE FROM meta WHERE name IN (:names)")
    fun deleteNames(names: List<String>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun put(row: MetaRow)
}
