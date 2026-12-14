package com.jeffers.phonediary.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.mainSourceInAnyModule
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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
@RunWith(RobolectricTestRunner::class)
class PreviousEnrollmentWipeTest {
    @get:Rule
    val storage = StorageRule()

    private fun event(id: String) =
        DeviceEvent(
            eventId = id,
            eventType = "SCREEN_TEXT",
            observedAt = "2026-11-30T00:00:00Z",
            payload = JsonObject(emptyMap()),
        )

    @Test
    fun `queued events from the previous family are dropped`() {
        val store = EventStore(storage.database)
        store.append(event("old-family-event"))
        assertEquals(1, store.size())

        store.clear()

        assertEquals(0, store.size())
    }

    @Test
    fun `the child's receipt from the previous family is dropped`() {
        val log = CaptureLog(storage.database)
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

    /**
     * A re-pair must not leave the previous family's record in the file's blocks.
     *
     * `AtomicFileStore.writeText` renames a staged document over the old one, which releases the
     * old inode without touching it. The alias here is a hard link to that inode: it survives the
     * rename, so what it reads afterwards is exactly what a filesystem-level reader would find
     * where the previous enrollment used to be. With the plain rename it is still the old JSON;
     * with [AtomicFileStore.replaceErasingOld] it is the zeroed file `SecureErase` left behind.
     */
    @Test
    fun `a re-pair erases the previous device's record instead of renaming over it`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = fakeStore(context)
        val file = File(context.noBackupFilesDir, "device.json")
        store.save(enrollment("device-old"))
        val before = file.readBytes()

        val alias = File(context.noBackupFilesDir, "device.json-as-found")
        Files.createLink(alias.toPath(), file.toPath())
        try {
            store.save(enrollment("device-new"))

            assertTrue("the new enrollment must be readable", file.readText().contains("device-new"))
            val leftover = alias.readBytes()
            assertEquals("erasure overwrites the file rather than shortening it", before.size, leftover.size)
            assertTrue("the previous family's record must be gone", leftover.all { byte -> byte == 0.toByte() })
        } finally {
            alias.delete()
        }
    }

    /** The control: an ordinary save is the same record, and keeps the cheap atomic rename. */
    @Test
    fun `an ordinary save of the same device keeps the previous inode untouched`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = fakeStore(context)
        val file = File(context.noBackupFilesDir, "device.json")
        store.save(enrollment("device-one"))
        val before = file.readBytes()

        val alias = File(context.noBackupFilesDir, "device.json-as-found")
        Files.createLink(alias.toPath(), file.toPath())
        try {
            store.save(enrollment("device-one").copy(lastSyncAtEpochMillis = 42))

            assertTrue("the same phone's newer record must be readable", file.readText().contains("42"))
            assertNotEquals("a token rotation must not pay for an erase", 0, alias.readBytes().size)
            assertTrue(
                "the previous document is only released, not rewritten",
                alias.readBytes().contentEquals(before),
            )
        } finally {
            alias.delete()
        }
    }

    private fun fakeStore(context: Context) =
        DeviceStore(
            context,
            wrapSecret = { bytes, domain -> "wrapped:$domain:${bytes.size}" },
            unwrapSecret = { _, _ -> ByteArray(0) },
            isSealed = { value -> value.startsWith("wrapped:") },
        )

    private fun enrollment(deviceId: String) =
        Enrollment(
            deviceId = deviceId,
            familyId = "family-1",
            familyName = "The Jeffers",
            deviceName = "Phone",
            keyFingerprint = "fingerprint",
            publicKeyPem = "pem",
            wrappedPrivateKey = "wrapped:private",
        )
}
