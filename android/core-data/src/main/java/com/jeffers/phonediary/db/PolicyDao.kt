package com.jeffers.phonediary.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/**
 * The one signed policy the phone is enforcing.
 *
 * REPLACE on a fixed primary key means a save is idempotent and there is never a moment
 * with two policies or none, which is what the fail-closed policy applier relies on.
 */
@Dao
interface PolicyDao {
    @Query("SELECT * FROM policy WHERE id = 1")
    fun load(): PolicyRow?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun put(row: PolicyRow)

    @Query("DELETE FROM policy")
    fun clear()
}
