package com.jeffers.phonediary.data

import com.jeffers.phonediary.data.EventStore
import com.jeffers.phonediary.mainSourceInAnyModule
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * What a re-pair must forget.
 *
 * Pairing binds this phone to a family, and a phone can be paired again into a different
 * one. A pause, a queue of undelivered events, or the child's own capture receipt from the
 * previous family are all facts about that family: leaving them behind keeps a stranger's
 * app blocked, uploads one household's diary into another's page, or shows the child a
 * receipt for a family they are no longer in.
 *
 * `EnrollmentService.pair` cannot be called from a JVM test — it signs in, enrolls over the
 * network and wraps a Keystore key — so these pin the two halves that can be checked
 * without a phone: each store's `clear()` really empties it, and the pairing source wipes
 * only after the new enrollment is durably saved. The order is the invariant that matters:
 * a failed pairing must leave the previous enrollment whole, and a push wake-up must not
 * start a sync between the save and the wipe.
 */
class PreviousEnrollmentWipeTest {
    private fun tempFile(name: String): File = File(Files.createTempDirectory("re-pair").toFile(), name)

    private fun event(id: String) =
        DeviceEvent(
            eventId = id,
            eventType = "SCREEN_TEXT",
            observedAt = "2026-11-30T00:00:00Z",
            payload = JsonObject(emptyMap()),
        )

    @Test
    fun `queued events from the previous family are dropped`() {
        val store = EventStore(tempFile("events.json"))
        store.append(event("old-family-event"))
        assertEquals(1, store.size())

        store.clear()

        assertEquals(0, store.size())
    }

    @Test
    fun `the child's receipt from the previous family is dropped`() {
        val log = CaptureLog(tempFile("captures.json"))
        log.record("NOTIFICATION_POSTED", "messages", 1_700_000_000_000L)
        assertEquals(1, log.all().size)

        log.clear()

        assertTrue(log.all().isEmpty())
    }

    @Test
    fun `pairing wipes only after the new enrollment is saved`() {
        val source = mainSourceInAnyModule("java/com/jeffers/phonediary/pairing/EnrollmentService.kt")
        val saved = source.indexOf("DeviceStore(context).save(enrollment)")
        assertTrue("the new enrollment must be saved during pairing", saved >= 0)

        val wipes =
            listOf(
                "PolicyStore(context).clear()",
                "BonusStore(context).clear()",
                "UsageLedger(context).clear()",
                "PauseStore(context).clear()",
                "EventStore(context).clear()",
                "CaptureLog.forContext(context).clear()",
            )
        for (wipe in wipes) {
            val at = source.indexOf(wipe)
            assertTrue("$wipe must run during pairing", at > saved)
        }

        // Registration at the end: a push wake-up can start a sync immediately, so it must
        // not be able to run between the save and the wipe.
        val registered = source.indexOf("UnifiedPushRegistrar.registerIfAvailable(context)")
        assertTrue("push registration must still happen during pairing", registered > saved)
        for (wipe in wipes) {
            assertTrue("$wipe must run before push registration", source.indexOf(wipe) < registered)
        }
    }
}
