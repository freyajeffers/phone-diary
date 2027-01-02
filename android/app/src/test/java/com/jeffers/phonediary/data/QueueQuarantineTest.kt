package com.jeffers.phonediary.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.db.DeadLetterRow
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.db.PhoneDiaryDatabase
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.UUID

/**
 * What happens to an event the server will never accept (R12-A1-05).
 *
 * The queue's safety argument used to end at "the row is deleted and the child's receipt says
 * so". That is a record of a loss, not the thing that was lost: the phone is the system of
 * record for its own history, so a row the server refuses belongs on the phone, and the queue
 * carries a signed receipt naming it. These tests run against a real Room database, so the
 * table, the trim and the transaction are the ones the app uses.
 */
@RunWith(RobolectricTestRunner::class)
class QueueQuarantineTest {
    @get:Rule
    val offMain = OffMainThreadRule()

    private lateinit var context: Context
    private lateinit var name: String
    private lateinit var database: PhoneDiaryDatabase
    private lateinit var store: EventStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        name = "dead-letters-${UUID.randomUUID()}.db"
        database = DiaryDatabase.open(context, name, FrameworkSQLiteOpenHelperFactory())
        store = EventStore(database)
    }

    @After
    fun tearDown() {
        database.close()
        context.deleteDatabase(name)
    }

    private fun event(
        id: String,
        type: String = "NOTIFICATION_POSTED",
    ): DeviceEvent =
        DeviceEvent(
            eventId = id,
            eventType = type,
            observedAt = "2026-12-13T10:00:00Z",
            payload = JsonObject(emptyMap()),
        )

    @Test
    fun `a refused event is kept on the shelf instead of deleted`() {
        store.append(event("bad"))
        store.append(event("good"))

        assertEquals(1, store.quarantine(listOf(event("bad"))))

        val letters = database.deadLetters().all()
        assertEquals(1, letters.size)
        assertEquals("bad", letters.single().eventId)
        assertEquals("NOTIFICATION_POSTED", letters.single().eventType)
        assertEquals("an ordinary event is not a governance event", 0, letters.single().security)
        assertTrue("the payload is kept whole", letters.single().payload.contains("\"bad\""))
        assertEquals(
            "only the refused row left the queue",
            listOf("good"),
            store.peek().filterNot { it.eventType == QueueQuarantine.EVENT_TYPE }.map { it.eventId },
        )
    }

    @Test
    fun `the queue carries a receipt naming what it set aside`() {
        store.append(event("bad"))
        store.quarantine(listOf(event("bad")))

        val receipt = store.peek().single { it.eventType == QueueQuarantine.EVENT_TYPE }
        val payload = receipt.payload
        assertEquals(1, payload["count"]?.jsonPrimitive?.int)
        assertEquals("bad", payload["event_ids"]?.jsonPrimitive?.contentOrNull)
        assertEquals("NOTIFICATION_POSTED", payload["event_types"]?.jsonPrimitive?.contentOrNull)
        assertEquals(0, payload["security_events"]?.jsonPrimitive?.int)
        assertTrue("the receipt names a digest over the whole set", payload.containsKey("digest"))
        assertEquals(
            "the receipt names the id a signature would cover",
            receipt.eventId,
            payload["signed_event_id"]?.jsonPrimitive?.contentOrNull,
        )
    }

    @Test
    fun `the digest covers every row, not just the ones the receipt names`() {
        val many = (1..QueueQuarantine.MAX_NAMED + 5).map { i -> event("e$i") }
        val letters = QueueQuarantine.letters(many)

        assertFalse(
            "the digest changes when a row the receipt does not name changes",
            QueueQuarantine.digest(letters) ==
                QueueQuarantine.digest(letters.dropLast(1) + letters.last().copy(eventType = "SCREEN_ON")),
        )
    }

    @Test
    fun `a governance event is quarantined but marked as one`() {
        store.append(event("stop", type = "EMERGENCY_STOP_COLLECTION"))

        store.quarantine(listOf(event("stop", type = "EMERGENCY_STOP_COLLECTION")))

        assertEquals(1, database.deadLetters().securityCount())
        val receipt = store.peek().single { it.eventType == QueueQuarantine.EVENT_TYPE }
        assertEquals(1, receipt.payload["security_events"]?.jsonPrimitive?.int)
    }

    @Test
    fun `the shelf is bounded and keeps the newest letters`() {
        // One more than the cap, so exactly one has to go — the oldest.
        val many = (1..QueueQuarantine.MAX_LETTERS + 1).map { i -> event("e$i") }
        many.forEach { store.append(it) }

        store.quarantine(many)

        val kept = database.deadLetters().all()
        assertEquals(QueueQuarantine.MAX_LETTERS, kept.size)
        assertTrue("the oldest letter is the one that goes", kept.none { it.eventId == "e1" })
        assertTrue("the newest letter stays", kept.any { it.eventId == "e${QueueQuarantine.MAX_LETTERS + 1}" })
    }

    @Test
    fun `a settled event leaves the queue without becoming a letter`() {
        // The probes of a poison-pill search are real uploads: rows they stored are done with.
        store.append(event("ok"))
        store.append(event("bad"))

        assertEquals(1, store.settle(listOf("ok")))

        assertEquals(0, database.deadLetters().count())
        assertEquals(listOf("bad"), store.peek().map { it.eventId })
    }

    @Test
    fun `a re-pair empties the shelf as well as the queue`() {
        store.append(event("bad"))
        store.quarantine(listOf(event("bad")))

        store.clear()

        assertEquals(0, database.deadLetters().count())
        assertEquals(0, store.peek().size)
    }

    @Test
    fun `quarantining the same row twice keeps one letter and one receipt`() {
        val bad = event("bad")
        store.append(bad)
        assertEquals(1, store.quarantine(listOf(bad)))

        // The second pass finds nothing left to remove: the row is already on the shelf.
        assertEquals(0, store.quarantine(listOf(bad)))

        assertEquals("the shelf is keyed by event id", 1, database.deadLetters().count())
        assertEquals(
            "a no-op pass must not summarise itself again",
            1,
            store.peek().count { it.eventType == QueueQuarantine.EVENT_TYPE },
        )
    }

    @Test
    fun `a refused receipt is kept but not summarised by another receipt`() {
        // The receipt is an ordinary queued event and the server can refuse it too.
        store.append(event("bad"))
        store.quarantine(listOf(event("bad")))
        val receipt = store.peek().single { it.eventType == QueueQuarantine.EVENT_TYPE }

        assertEquals(1, store.quarantine(listOf(receipt)))

        assertEquals("the receipt itself is on the shelf", 2, database.deadLetters().count())
        assertTrue(
            "the shelf keeps the receipt's payload, so the count it named is still readable",
            database.deadLetters().all().any { it.eventType == QueueQuarantine.EVENT_TYPE },
        )
        assertTrue(
            "no second receipt: the loop would never end",
            store.peek().none { it.eventType == QueueQuarantine.EVENT_TYPE },
        )
    }

    @Test
    fun `no message is lost when the same row is quarantined twice`() {
        store.append(event("bad"))
        store.append(event("good"))
        val bad = event("bad")

        store.quarantine(listOf(bad))
        store.quarantine(listOf(bad))

        val accounted =
            database.deadLetters().all().map { it.eventId } +
                store.peek().filterNot { it.eventType == QueueQuarantine.EVENT_TYPE }.map { it.eventId }
        assertEquals("every event is on the shelf or still queued", listOf("bad", "good"), accounted.sorted())
    }

    @Test
    fun `the state is entered by a refusal and left when a batch settles`() {
        assertEquals(QueueQuarantine.HEALTHY, store.quarantineHealth().state)

        store.append(event("bad"))
        store.quarantine(listOf(event("bad")))
        val stuck = store.quarantineHealth()
        assertEquals(QueueQuarantine.QUARANTINED, stuck.state)
        assertEquals(1, stuck.streak)
        assertEquals(1, stuck.letters)
        assertTrue("the receipt is pointed at", stuck.lastReceipt.isNotEmpty())

        store.settled()

        val recovered = store.quarantineHealth()
        assertEquals(QueueQuarantine.HEALTHY, recovered.state)
        assertEquals(0, recovered.streak)
        assertEquals("the letters stay as evidence", 1, recovered.letters)
    }

    @Test
    fun `a dismissed queue does not re-enter the state by being re-read`() {
        store.append(event("bad"))
        store.quarantine(listOf(event("bad")))
        store.settled()

        // Reading is not a transition: only another refusal sets it again.
        assertEquals(QueueQuarantine.HEALTHY, store.quarantineHealth().state)
        assertEquals(QueueQuarantine.HEALTHY, store.quarantineHealth().state)
    }

    /**
     * The schema change that added the shelf, against a database that already holds a queue.
     *
     * Version 1 is built by hand from `schemas/.../1.json` — the same statements Room wrote when
     * it created the file on a phone — and then opened by [DiaryDatabase], which is the code
     * path a real upgrade takes. A destructive fallback would pass a coarser test and lose a
     * child's diary, so this one asserts the rows are still there afterwards.
     */
    @Test
    fun `an installed version-one database keeps its queue through the upgrade`() {
        database.close()
        context.deleteDatabase(name)
        writeVersionOneDatabase()

        val upgraded = DiaryDatabase.open(context, name, FrameworkSQLiteOpenHelperFactory())
        try {
            val events = upgraded.events().oldest(10)
            assertEquals("the queue survives the upgrade", 1, events.size)
            assertEquals("kept", events.single().eventId)
            // And the new table is usable on the migrated file.
            upgraded.deadLetters().insert(
                DeadLetterRow(
                    eventId = "fresh",
                    eventType = "NOTIFICATION_POSTED",
                    observedAt = "2026-12-13T10:00:00Z",
                    localSeq = 1,
                    quarantinedAt = 0L,
                    security = 0,
                    payload = "{}",
                ),
            )
            assertEquals(1, upgraded.deadLetters().count())
        } finally {
            upgraded.close()
        }
    }

    /** The version-one file, as Room 1 wrote it. */
    private fun writeVersionOneDatabase() {
        val path = context.getDatabasePath(name)
        path.parentFile?.mkdirs()
        path.delete()
        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `events` (`seq` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`event_id` TEXT NOT NULL, `event_type` TEXT NOT NULL, `notification_key` TEXT, " +
                    "`content_hash` TEXT, `payload` TEXT NOT NULL)",
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_events_event_id` ON `events` (`event_id`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_events_notification_key` ON `events` (`notification_key`)")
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
            // Room's own bookkeeping, with the identity hash of the version it describes.
            db.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
            db.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id, identity_hash) VALUES(42, ?)",
                arrayOf(V1_IDENTITY_HASH),
            )
            db.execSQL(
                "INSERT INTO events (event_id, event_type, notification_key, content_hash, payload) " +
                    "VALUES ('kept', 'NOTIFICATION_POSTED', NULL, NULL, '{}')",
            )
            db.version = 1
        }
    }

    private companion object {
        /** The identity hash in `schemas/com.jeffers.phonediary.db.PhoneDiaryDatabase/1.json`. */
        const val V1_IDENTITY_HASH = "5aada9365fdea8b21d99a1e77db14be8"
    }
}
