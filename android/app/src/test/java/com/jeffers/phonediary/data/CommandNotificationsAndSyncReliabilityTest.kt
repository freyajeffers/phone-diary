package com.jeffers.phonediary.data

import com.jeffers.phonediary.notifications.EventStore
import com.jeffers.phonediary.sync.QueueAdvance
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * What a sync pass does when the server does not take the whole batch.
 *
 * `SyncWorker` cannot run in a JVM test — it needs a Context, WorkManager and a network — so
 * the decision that used to be inline in it lives in [QueueAdvance] and is asserted here,
 * together with the store it advances. The source-level checks at the bottom pin what the
 * extraction must not change: the fail-closed three-argument `PolicyApplier.apply`, consent
 * reconciliation, UnifiedPush wake handling, and the single-flight gate.
 *
 * The failure the queue half exists for: it advanced only when the server accepted every
 * event in the envelope. `rpc_ingest_events_v1` counts a replay, a blocked app and a
 * malformed event as `rejected`/`blocked`, not `accepted`, so a single such event anywhere
 * in a 500-event batch pinned the queue — the phone re-sent the same events every pass, the
 * server discarded them every pass, and the diary silently stopped growing.
 */
class CommandNotificationsAndSyncReliabilityTest {
    private fun tempFile(name: String): File = File(Files.createTempDirectory("queue").toFile(), name)

    private fun event(id: String) =
        DeviceEvent(
            eventId = id,
            eventType = "SCREEN_TEXT",
            observedAt = "2026-11-30T00:00:00Z",
            payload = JsonObject(emptyMap()),
        )

    /** The `events` result of `rpc_sync_v1`, as the server shapes it. */
    private fun response(vararg counts: Pair<String, Int>): JsonObject =
        buildJsonObject {
            put(
                "events",
                buildJsonObject {
                    counts.forEach { (name, value) -> put(name, value) }
                },
            )
        }

    @Test
    fun `a batch the server settled advances the whole queue`() {
        // 480 stored, 15 rejected as malformed or too old, 5 blocked by a parent: every
        // event has an answer, so none of them belongs in the queue any more.
        val settlement =
            QueueAdvance.settled(
                queued = 500,
                sent = 500,
                response = response("accepted" to 480, "rejected" to 15, "blocked" to 5),
            )

        assertEquals(480, settlement.accepted)
        assertEquals(15, settlement.rejected)
        assertEquals(5, settlement.blocked)
        assertEquals(500, settlement.removable)
    }

    @Test
    fun `a batch of replays drains instead of stalling forever`() {
        // The documented crash: the app was killed after the 200 OK and before the trim, so
        // the next pass re-sends events the server already stored. Every one comes back as a
        // replay — accepted 0 — and the old `accepted == sent` rule kept them for ever.
        val settlement =
            QueueAdvance.settled(
                queued = 500,
                sent = 500,
                response = response("accepted" to 0, "rejected" to 500, "blocked" to 0),
            )

        assertEquals("a replay has a final answer too", 500, settlement.removable)
    }

    @Test
    fun `one rejected event no longer holds back the accepted ones`() {
        val settlement =
            QueueAdvance.settled(
                queued = 3,
                sent = 3,
                response = response("accepted" to 2, "rejected" to 1, "blocked" to 0),
            )

        assertEquals(3, settlement.removable)
    }

    @Test
    fun `a sample held only in memory is never removed from the store`() {
        // The location sample is appended to the envelope, not to the queue: three queued
        // events plus one sample is four sent, and only three can come back out of the store.
        val settlement =
            QueueAdvance.settled(
                queued = 3,
                sent = 4,
                response = response("accepted" to 4, "rejected" to 0, "blocked" to 0),
            )

        assertEquals(3, settlement.removable)
    }

    @Test
    fun `a server that does not report rejections keeps what it did not accept`() {
        // Before `rejected` existed there is no way to tell "discarded" from "not processed",
        // so only the explicitly accepted events advance.
        val settlement =
            QueueAdvance.settled(
                queued = 5,
                sent = 5,
                response = response("accepted" to 2),
            )

        assertNull("the count is missing, not zero", settlement.rejected)
        assertEquals(2, settlement.removable)
    }

    @Test
    fun `a response with no events collection advances nothing`() {
        val settlement = QueueAdvance.settled(queued = 4, sent = 4, response = buildJsonObject { })

        assertEquals(0, settlement.removable)
    }

    @Test
    fun `an inflated accepted count cannot remove events that were never sent`() {
        val settlement =
            QueueAdvance.settled(
                queued = 4,
                sent = 4,
                response = response("accepted" to 9, "rejected" to 0, "blocked" to 0),
            )

        assertEquals(4, settlement.removable)
    }

    @Test
    fun `an empty queue advances by nothing`() {
        assertEquals(
            0,
            QueueAdvance.advanceBy(queued = 0, sent = 0, accepted = 0, rejected = 0, blocked = 0),
        )
    }

    @Test
    fun `the store really shortens by what the settlement allows`() {
        val store = EventStore(tempFile("events.json"))
        store.append(event("e1"))
        store.append(event("e2"))
        store.append(event("e3"))

        val settlement =
            QueueAdvance.settled(
                queued = 3,
                sent = 3,
                response = response("accepted" to 2, "rejected" to 1, "blocked" to 0),
            )
        store.removeFirst(settlement.removable)

        assertEquals("the queue kept events the server had finished with", 0, store.size())
    }

    @Test
    fun `the worker advances the queue from the settlement rule`() {
        val source = File("src/main/java/com/jeffers/phonediary/sync/SyncWorker.kt").readText()

        assertTrue(
            "SyncWorker must decide the advance through QueueAdvance",
            source.contains("QueueAdvance.settled("),
        )
        assertFalse(
            "the accepted-everything rule was the stall; it must not come back",
            source.contains("accepted == pending.size"),
        )
        assertTrue(
            "the queue is advanced with what the store itself holds",
            source.contains("val queued = events.peek()"),
        )
    }

    @Test
    fun `the pass still reconciles consent, push and the three-argument policy apply`() {
        val worker = File("src/main/java/com/jeffers/phonediary/sync/SyncWorker.kt").readText()

        assertTrue(
            "the fail-closed three-argument PolicyApplier.apply must be preserved",
            worker.contains("PolicyApplier.apply(api, PolicyStore(context), context)"),
        )
        assertTrue(
            "ConsentCoordinator.syncRequiredCategories must still run each pass",
            worker.contains("ConsentCoordinator") && worker.contains("syncRequiredCategories"),
        )
        assertTrue(
            "UnifiedPush wake handling must still reconcile the registration",
            worker.contains("PushRegistrationReconciler"),
        )
        assertTrue(
            "one sync envelope in flight at a time",
            worker.contains("SyncGate.run"),
        )
    }
}
