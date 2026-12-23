package com.jeffers.phonediary.db

import androidx.room.Database
import androidx.room.RoomDatabase

/**
 * The encrypted local store: the upload queue, the signed policy, the child's receipt, and the
 * shelf of events the server refused — everything the phone needs between syncs.
 *
 * Version 1 was the first schema. Version 2 adds `dead_letters` (R12-A1-05): a row the server
 * refuses forever used to be deleted from the queue with nothing to show for it, and this table
 * is where it goes instead. Version 3 adds the signed envelope, the signature and the envelope
 * version to `policy`, so the Diary page can verify the signature that was accepted instead of
 * trusting that it once was. The file is opened by [DiaryDatabase], which owns the key, the
 * migrations from the JSON files and from earlier schema versions, and the fail-closed
 * behaviour; this class is only the schema and the DAO surface.
 */
@Database(
    entities = [EventRow::class, PolicyRow::class, CaptureRow::class, MetaRow::class, DeadLetterRow::class],
    version = 3,
    exportSchema = true,
)
abstract class PhoneDiaryDatabase : RoomDatabase() {
    abstract fun events(): EventDao

    abstract fun threads(): ThreadDao

    abstract fun policy(): PolicyDao

    abstract fun captures(): LedgerDao

    abstract fun meta(): MetaDao

    abstract fun deadLetters(): DeadLetterDao

    abstract fun audit(): DiaryAuditDao
}
