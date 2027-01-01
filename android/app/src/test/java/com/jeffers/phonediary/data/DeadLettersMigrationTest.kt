package com.jeffers.phonediary.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.db.PhoneDiaryDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.UUID

/**
 * The v1 → v2 upgrade that adds `dead_letters` (R12-A1-05).
 *
 * A migration is the one schema change a test cannot prove by building a fresh database: a
 * phone that already holds a diary at version 1 must keep every event it recorded and gain the
 * table the quarantine writes to. The v1 database here is built from the exported schema the
 * app shipped (`core-data/schemas/.../1.json`) — the four tables and the identity hash Room
 * wrote — then opened by the real [DiaryDatabase] so the migration that runs is the app's own.
 */
@RunWith(RobolectricTestRunner::class)
class DeadLettersMigrationTest {
    @get:Rule
    val offMain = OffMainThreadRule()

    private lateinit var context: Context
    private lateinit var name: String
    private var database: PhoneDiaryDatabase? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        name = "dead-letters-migration-${UUID.randomUUID()}.db"
    }

    @After
    fun tearDown() {
        database?.close()
        context.deleteDatabase(name)
    }

    private fun file() = context.getDatabasePath(name)

    private fun createVersionOne() {
        val file = file()
        file.parentFile?.let { parent -> if (!parent.exists()) parent.mkdirs() }
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            // The v1 schema as Room exported it (schemas/.../1.json), table for table.
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `events` (`seq` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`event_id` TEXT NOT NULL, `event_type` TEXT NOT NULL, `notification_key` TEXT, " +
                    "`content_hash` TEXT, `payload` TEXT NOT NULL)",
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_events_event_id` ON `events` (`event_id`)")
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_events_notification_key` ON `events` (`notification_key`)",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `policy` (`id` INTEGER NOT NULL, `revision` INTEGER NOT NULL, " +
                    "`key_id` TEXT NOT NULL, `signing_key_pem` TEXT NOT NULL, `canonical` TEXT NOT NULL, " +
                    "`body` TEXT NOT NULL, `applied_at` INTEGER NOT NULL, PRIMARY KEY(`id`))",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `captures` (`seq` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`recorded_at` INTEGER NOT NULL, `type` TEXT NOT NULL, `label` TEXT NOT NULL)",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_captures_recorded_at` ON `captures` (`recorded_at`)")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `meta` (`name` TEXT NOT NULL, `value` TEXT NOT NULL, PRIMARY KEY(`name`))",
            )
            db.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
            db.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id,identity_hash) " +
                    "VALUES(42, '5aada9365fdea8b21d99a1e77db14be8')",
            )
            db.execSQL(
                "INSERT INTO events (event_id, event_type, payload) VALUES ('evt-1', 'LIMIT_REACHED', '{}')",
            )
            db.version = 1
        } finally {
            db.close()
        }
    }

    @Test
    fun `an upgrade keeps the diary and adds the dead-letter table`() {
        createVersionOne()

        database = DiaryDatabase.open(context, name, FrameworkSQLiteOpenHelperFactory())

        val events = database!!.query("SELECT event_id, event_type FROM events", null)
        events.use { cursor ->
            assertTrue("the v1 event must survive the upgrade", cursor.moveToFirst())
            assertEquals("evt-1", cursor.getString(0))
            assertEquals("LIMIT_REACHED", cursor.getString(1))
            assertEquals("one row before, one row after", 1, cursor.count)
        }

        val table = database!!.query("SELECT name FROM sqlite_master WHERE type='table' AND name='dead_letters'", null)
        table.use { cursor -> assertTrue("the dead-letter table must be created", cursor.moveToFirst()) }

        val columns =
            database!!.query("PRAGMA table_info(`dead_letters`)", null).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(cursor.getString(1))
                }
            }
        assertEquals(
            listOf(
                "seq",
                "event_id",
                "event_type",
                "observed_at",
                "local_seq",
                "quarantined_at",
                "security",
                "payload",
                // v3: the payload digest the Diary audit recomputes.
                "payload_sha256",
            ),
            columns,
        )

        // The v1 event migrated to v3 keeps its text and gains the audit's two columns as null,
        // which the audit reports as "not recorded" rather than as broken.
        val migrated = database!!.query("SELECT event_id, payload_sha256, chain_hash FROM events", null)
        migrated.use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("evt-1", cursor.getString(0))
            assertTrue("a row written before the digest existed has none", cursor.isNull(1))
            assertTrue("and no chain link either", cursor.isNull(2))
        }

        // The unique index is what makes a re-quarantine of one row a no-op rather than a copy.
        val writable = database!!.openHelper.writableDatabase
        writable.execSQL(
            "INSERT INTO dead_letters (event_id, event_type, observed_at, local_seq, quarantined_at, security, payload) " +
                "VALUES ('evt-2', 'NOTIFICATION_POSTED', '2026-12-13T00:00:00Z', NULL, 1, 0, '{}')",
        )
        val unique =
            runCatching {
                writable.execSQL(
                    "INSERT INTO dead_letters (event_id, event_type, observed_at, local_seq, quarantined_at, security, payload) " +
                        "VALUES ('evt-2', 'NOTIFICATION_POSTED', '2026-12-13T00:00:00Z', NULL, 1, 0, '{}')",
                )
            }
        assertTrue("a dead letter is keyed by its event id", unique.isFailure)
    }
}
