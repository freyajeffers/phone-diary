package com.jeffers.phonediary.admin

import com.jeffers.phonediary.mainSourceInAnyModule
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The device-admin moments, and the one that must not leave the phone.
 *
 * `R12-A1-06` asks for the request and the completed removal to reach a family, because the
 * receipt they used to live in is erased by the uninstall that follows. The server's event
 * vocabulary is closed — `event_type_allowed` is consulted by `device_events_known_type`, which
 * refuses the *whole batch* — so an event type the server does not know is not a harmless extra:
 * it is a poison pill that quarantines itself and pushes a `QUEUE_QUARANTINED` line into the
 * family's diary in place of the receipt it was meant to deliver.
 *
 * That is exactly what an innocuous-looking third type did: `ADMIN_ACTIVATED` was queued beside
 * the two the audit names, and the vocabulary holds only the two. These tests pin both halves of
 * the contract — what the phone queues, and what the server accepts — against each other, so the
 * next receipt added to either side fails here instead of on a handset.
 */
class AdminReceiptsTest {
    @Test
    fun `the queued guard events are the two the server's vocabulary holds`() {
        val vocabulary = serverVocabulary()

        assertTrue(
            "${AdminReceipts.DEACTIVATE_REQUESTED} must be storable",
            AdminReceipts.DEACTIVATE_REQUESTED in vocabulary,
        )
        assertTrue("${AdminReceipts.DEACTIVATED} must be storable", AdminReceipts.DEACTIVATED in vocabulary)
    }

    @Test
    fun `an activation is a receipt on the phone, never a queued event`() {
        assertFalse(
            "${AdminReceipts.ACTIVATED} is not in the server's vocabulary, so queueing it would quarantine a batch",
            AdminReceipts.ACTIVATED in serverVocabulary(),
        )

        val source = mainSourceInAnyModule("java/com/jeffers/phonediary/admin/UserSpaceAdmin.kt")
        assertTrue(
            "onEnabled must write only the phone's own receipt",
            source.contains("receipt(context, ADMIN_ACTIVATED"),
        )
        assertFalse(
            "onEnabled must not queue the activation",
            source.contains("report(context, ADMIN_ACTIVATED"),
        )
        for (queued in listOf("report(context, ADMIN_DEACTIVATE_REQUESTED", "report(context, ADMIN_DEACTIVATED")) {
            assertTrue("$queued must reach the queue", source.contains(queued))
        }
    }

    @Test
    fun `the receipt names the phone and the moment`() {
        val observedAt = "2026-12-13T21:04:05Z"

        val event =
            AdminReceipts.event(
                type = AdminReceipts.DEACTIVATED,
                observedAt = observedAt,
                deviceName = "Casey's phone",
            )

        assertEquals(AdminReceipts.DEACTIVATED, event.eventType)
        assertEquals(observedAt, event.observedAt)
        assertEquals("Casey's phone", event.payload["device_name"]?.jsonPrimitive?.content)
        assertEquals(observedAt, event.payload["when"]?.jsonPrimitive?.content)
        assertTrue("a receipt is an event id a parent can point at", event.eventId.isNotBlank())
    }

    @Test
    fun `the flush finishes inside the receiver's ten-second leash`() {
        // `goAsync()` gives a broadcast ten seconds before the platform gives up on it. The
        // wait is the only part of the callback this class controls, so it has to leave room
        // for the write and the return.
        assertTrue(AdminReceipts.FLUSH_TIMEOUT_MILLIS in 1..9_999)
        assertTrue(UserSpaceAdminState.SYNC_TIMEOUT_MILLIS <= AdminReceipts.FLUSH_TIMEOUT_MILLIS)
    }

    /**
     * The expedited sync runs under the pending result, off the main thread, one at a time.
     *
     * Three properties, each one a failure this card exists to prevent: a sync that blocks the
     * receiver's main thread is an ANR rather than an upload; a pending result that is never
     * finished keeps the process alive until the platform kills it; and two overlapping syncs
     * of the same queue upload and trim the same batch twice.
     */
    @Test
    fun `the flush runs under a pending result, off the main thread, and finishes it`() {
        val source = mainSourceInAnyModule("java/com/jeffers/phonediary/admin/AdminReceipts.kt")
        val receiver = mainSourceInAnyModule("java/com/jeffers/phonediary/admin/UserSpaceAdmin.kt")

        assertTrue(
            "the receiver must take a pending result before doing the work",
            receiver.contains("goAsync()"),
        )
        assertTrue(
            "the pending result is what keeps the process alive, so it is passed to the receipt",
            receiver.contains("AdminReceipts.record(context, type, pending)"),
        )
        assertTrue(
            "the pending result must be finished on every path",
            source.contains("pending.finish()"),
        )
        assertTrue(
            "the sync must not run on the main thread",
            source.contains("CoroutineScope(SupervisorJob() + Dispatchers.IO)"),
        )
        assertTrue(
            "one sync at a time is the sync gate's rule",
            source.contains("UserSpaceAdminState.syncOnce("),
        )
    }

    /**
     * The closed vocabulary, as the newest migration that defines it states it.
     *
     * Read from the repository rather than restated here: a copy of the list in a test is a
     * second source of truth that agrees with itself. This is the same seam the phone crosses
     * at runtime, one line above the insert.
     */
    private fun serverVocabulary(): Set<String> {
        val files = File("../../supabase/migrations").listFiles { file -> file.extension == "sql" }.orEmpty()
        val definition = files.sortedBy { file -> file.name }.mapNotNull(::vocabularyBody).lastOrNull()
        assertTrue("no migration defines public.event_type_allowed", definition != null)
        val starting = definition.orEmpty()
        val body = starting.substringAfter("as \$").substringBefore(";")
        val matches = Regex("'([A-Z_]+)'").findAll(body)
        val vocabulary = matches.map { match -> match.groupValues[1] }.toSet()
        assertTrue("the vocabulary body must list event types (parsed $body)", vocabulary.isNotEmpty())
        return vocabulary
    }

    /**
     * The `event_type_allowed` body in [file], or null when that file does not define it.
     *
     * The header is matched with its `create [or replace] function` prefix on purpose: the newest
     * migration also carries a `comment on function public.event_type_allowed(text)` line, and
     * taking the last bare mention read the comment instead of the definition.
     */
    private fun vocabularyBody(file: File): String? {
        val text = file.readText()
        val headers = Regex(DEFINITION).findAll(text).toList()
        val header = headers.lastOrNull() ?: return null
        val after = text.substring(header.range.last + 1)
        val found = after.substringAfter("as \$", missingDelimiterValue = "")
        return found.substringBefore(";").ifBlank { null }
    }

    private companion object {
        const val DEFINITION = "create (?:or replace )?function public\\.event_type_allowed\\b"
    }
}
