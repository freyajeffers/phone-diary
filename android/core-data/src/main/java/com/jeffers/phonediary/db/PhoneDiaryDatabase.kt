package com.jeffers.phonediary.db

import androidx.room.Database
import androidx.room.RoomDatabase

/**
 * The encrypted local store: the upload queue, the signed policy, and the child's
 * receipt — everything the phone needs between syncs.
 *
 * Version 1 is the first schema. The file is opened by [DiaryDatabase], which owns the
 * key, the migration from the JSON files, and the fail-closed behaviour; this class is
 * only the schema and the DAO surface.
 */
@Database(
    entities = [EventRow::class, PolicyRow::class, CaptureRow::class, MetaRow::class],
    version = 1,
    exportSchema = true,
)
abstract class PhoneDiaryDatabase : RoomDatabase() {
    abstract fun events(): EventDao

    abstract fun policy(): PolicyDao

    abstract fun captures(): LedgerDao

    abstract fun meta(): MetaDao
}
