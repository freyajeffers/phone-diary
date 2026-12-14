package com.jeffers.phonediary.data

import com.jeffers.phonediary.db.EventRow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The queue, the policy row and the receipt, at the edges the other tests do not reach.
 *
 * Everything here goes through the facades the app calls, against a real Room database;
 * only the SQLCipher page layer is missing, which the device test covers.
 */
@RunWith(RobolectricTestRunner::class)
class EncryptedStorageTest {
    @get:Rule
    val storage = StorageRule()

    @Test
    fun `a full queue keeps the newest events and drops from the front`() {
        val store = EventStore(storage.database)
        repeat(505) { i -> store.append(event("e$i")) }

        val kept = store.peek(1_000)
        assertEquals(500, kept.size)

        // R6-01: the receipt for what went takes a slot of its own and is written after the
        // newest event, so the queue holds one receipt per trim and the front of the queue sits
        // further along than one-in-one-out arithmetic would put it. The shape is what has to
        // hold — everything kept is a suffix of what was appended — and the loss has to be
        // accounted for rather than swallowed.
        val appended =
            kept
                .map { it.eventId }
                // Receipt rows are real UUIDs and some of them begin with "e"; only the
                // synthetic event ids this test appends are "e<index>". Matching the shape
                // rather than the first character is what keeps this test honest.
                .filter { EVENT_ID.matches(it) }
                .map { it.removePrefix("e").toInt() }
        assertEquals((505 - appended.size until 505).toList(), appended)
        val receipts = kept.filter { it.eventType == QueueOverflow.EVENT_TYPE }
        assertTrue("a trimmed queue says so", receipts.isNotEmpty())
        val evicted = receipts.sumOf { receipt -> receipt.payload["evicted"]?.jsonPrimitive?.int ?: 0 }
        assertEquals("every row the trim cost is in the receipts", 505 - appended.size, evicted)
    }

    @Test
    fun `an unchanged re-post is not recorded twice`() {
        val store = EventStore(storage.database)
        store.appendOrReplace("chat-key", notification("n1", "hash-a"))
        store.appendOrReplace("chat-key", notification("n1", "hash-a"))

        assertEquals(1, store.size())
    }

    @Test
    fun `a changed re-post replaces the queued event in place`() {
        val store = EventStore(storage.database)
        store.append(event("older"))
        store.appendOrReplace("chat-key", notification("n1", "hash-a"))
        store.appendOrReplace("chat-key", notification("n2", "hash-b"))

        val queued = store.peek()
        assertEquals(2, queued.size)
        assertEquals("older", queued.first().eventId)
        assertEquals("n2", queued.last().eventId)
    }

    @Test
    fun `a different notification key gets its own row`() {
        val store = EventStore(storage.database)
        store.appendOrReplace("one", notification("n1", "hash-a"))
        store.appendOrReplace("two", notification("n2", "hash-a"))

        assertEquals(2, store.size())
    }

    @Test
    fun `a queue drained by count removes exactly the front`() {
        val store = EventStore(storage.database)
        repeat(4) { i -> store.append(event("e$i")) }

        store.removeFirst(2)

        assertEquals(listOf("e2", "e3"), store.peek().map { it.eventId })
    }

    @Test
    fun `the policy is one row and clearing it leaves none`() {
        val store = PolicyStore(storage.database)
        store.save(policy(1))
        store.save(policy(2))

        assertEquals(2, store.load()?.revision)

        store.clear()

        assertNull(store.load())
    }

    @Test
    fun `a receipt label is clipped to eighty characters`() {
        val log = CaptureLog(storage.database)
        log.record("NOTIFICATION_POSTED", "x".repeat(200), 1_700_000_000_000L)

        val label = log.all().single().label

        assertEquals(80, label.length)
    }

    @Test
    fun `clearing the store leaves the other tables alone`() {
        val store = EventStore(storage.database)
        val policy = PolicyStore(storage.database)
        val log = CaptureLog(storage.database)
        store.append(event("e1"))
        policy.save(policy(9))
        log.record("BOOT", "phone restarts", 1_700_000_000_000L)

        store.clear()

        assertTrue(store.peek().isEmpty())
        assertEquals(9, policy.load()?.revision)
        assertEquals(1, log.all().size)
    }

    @Test
    fun `an event that cannot be decoded is skipped rather than failing the queue`() {
        val store = EventStore(storage.database)
        store.append(event("good"))
        val broken =
            EventRow(
                eventId = "broken",
                eventType = "SCREEN_TEXT",
                notificationKey = null,
                contentHash = null,
                payload = "{not json",
            )
        val events = storage.database.events()
        events.insert(broken)

        assertEquals(listOf("good"), store.peek().map { it.eventId })
    }

    private fun event(id: String) =
        DeviceEvent(
            eventId = id,
            eventType = "SCREEN_TEXT",
            observedAt = "2026-11-30T00:00:00Z",
            payload = JsonObject(emptyMap()),
        )

    private fun notification(
        id: String,
        hash: String,
    ) = DeviceEvent(
        eventId = id,
        eventType = "NOTIFICATION_POSTED",
        observedAt = "2026-11-30T00:00:00Z",
        payload =
            JsonObject(
                mapOf(
                    "notification_key" to JsonPrimitive("chat-key"),
                    "content_hash" to JsonPrimitive(hash),
                ),
            ),
    )

    private fun policy(revision: Int) =
        StoredPolicy(
            revision = revision,
            keyId = "key",
            signingKeyPem = "pem",
            canonical = "{}",
            body = "{}",
            appliedAtEpochMillis = revision.toLong(),
        )

    private companion object {
        /**
         * The ids this test appended, as opposed to a receipt's id.
         *
         * A `QUEUE_OVERFLOW` summary carries a bare UUID, and one UUID in sixteen starts with
         * `e` — so `startsWith("e")` reads a receipt as an appended event roughly every
         * sixteenth run and fails on `toInt()`.
         */
        val EVENT_ID = Regex("e\\d+")
    }
}
