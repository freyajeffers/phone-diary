package com.jeffers.phonediary.data

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.UUID

class ScreenScreenshotStoreTest {
    @Test
    fun `scaledDimensions downscales wide bitmaps proportionally and leaves narrow ones unchanged`() {
        assertEquals(480 to 1066, ScreenScreenshotStore.scaledDimensions(1080, 2400))
        assertEquals(360 to 800, ScreenScreenshotStore.scaledDimensions(360, 800))
        assertEquals(480 to 270, ScreenScreenshotStore.scaledDimensions(1920, 1080))
    }

    @Test
    fun `storageObjectPath normalizes valid UUIDs and rejects malformed identifiers`() {
        val f = "11111111-1111-4111-8111-111111111111"
        val d = "22222222-2222-4222-8222-222222222222"
        val e = "33333333-3333-4333-8333-333333333333"
        assertEquals("$f/$d/$e.webp", ScreenScreenshotStore.storageObjectPath(f.uppercase(), d, e))
        assertNull(ScreenScreenshotStore.storageObjectPath("../escape", d, e))
        assertNull(ScreenScreenshotStore.storageObjectPath(f, "not-a-uuid", e))
    }

    @Test
    fun `store seals reads deletes and prunes oldest files beyond cap`() {
        val dir = Files.createTempDirectory("pd-screenshots-test").toFile()
        try {
            val store =
                ScreenScreenshotStore(
                    directory = dir,
                    maxFiles = 2,
                    maxTotalBytes = 10_000L,
                    sealBytes = { bytes, domain -> "$domain:" + Base64.getEncoder().encodeToString(bytes) },
                    openBytes = { sealed, domain ->
                        require(sealed.startsWith("$domain:"))
                        Base64.getDecoder().decode(sealed.removePrefix("$domain:"))
                    },
                    keystoreAvailable = { true },
                )
            val id1 = UUID.randomUUID().toString()
            val id2 = UUID.randomUUID().toString()
            val id3 = UUID.randomUUID().toString()

            val first = store.save(id1, byteArrayOf(1, 2, 3), 480, 960)
            assertNotNull(first)
            assertEquals(64, first!!.sha256.length)
            assertFalse(first.file.readBytes().contentEquals(byteArrayOf(1, 2, 3)))
            assertArrayEquals(byteArrayOf(1, 2, 3), store.readBytes(id1))

            // Space timestamps so eviction order is deterministic.
            File(dir, "$id1.webp").setLastModified(1_000L)
            assertNotNull(store.save(id2, byteArrayOf(4, 5, 6), 480, 960))
            File(dir, "$id2.webp").setLastModified(2_000L)
            assertNotNull(store.save(id3, byteArrayOf(7, 8, 9), 480, 960))

            assertNull("oldest screenshot should be evicted past maxFiles", store.readBytes(id1))
            assertNotNull(store.readBytes(id2))
            assertNotNull(store.readBytes(id3))

            assertTrue(store.delete(id2))
            assertNull(store.readBytes(id2))
            assertFalse(store.delete("invalid-id"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `collection gate enforces local consent resolver for screen_screenshot`() {
        assertTrue(CollectionGate.requiresLocalConsent(CollectionGate.CATEGORY_SCREEN_SCREENSHOT))
        CollectionGate.install(resolver = { it != CollectionGate.CATEGORY_SCREEN_SCREENSHOT })
        assertFalse(CollectionGate.allows(CollectionGate.CATEGORY_SCREEN_SCREENSHOT))
        CollectionGate.install(resolver = { it == CollectionGate.CATEGORY_SCREEN_SCREENSHOT })
        assertTrue(CollectionGate.allows(CollectionGate.CATEGORY_SCREEN_SCREENSHOT))
    }

    @Test
    fun `uploadPendingScreenshots retains pending and queued-later copies and deletes synced leftovers`() {
        val dir = Files.createTempDirectory("pd-screenshots-upload-test").toFile()
        try {
            val store =
                ScreenScreenshotStore(
                    directory = dir,
                    maxFiles = 5,
                    maxTotalBytes = 10_000L,
                    sealBytes = { bytes, domain -> "$domain:" + Base64.getEncoder().encodeToString(bytes) },
                    openBytes = { sealed, domain ->
                        require(sealed.startsWith("$domain:"))
                        Base64.getDecoder().decode(sealed.removePrefix("$domain:"))
                    },
                    keystoreAvailable = { true },
                )
            val familyId = "11111111-1111-4111-8111-111111111111"
            val deviceId = "22222222-2222-4222-8222-222222222222"
            val pendingId = "33333333-3333-4333-8333-333333333333"
            val queuedLaterId = "44444444-4444-4444-8444-444444444444"
            val leftoverId = "55555555-5555-4555-8555-555555555555"
            val pendingPath = ScreenScreenshotStore.storageObjectPath(familyId, deviceId, pendingId)!!

            assertNotNull(store.save(pendingId, byteArrayOf(1, 2, 3), 480, 960))
            assertNotNull(store.save(queuedLaterId, byteArrayOf(4, 5, 6), 480, 960))
            assertNotNull(store.save(leftoverId, byteArrayOf(7, 8, 9), 480, 960))

            val uploadedPaths = mutableListOf<String>()
            val pendingEvent =
                DeviceEvent(
                    eventId = pendingId,
                    eventType = "SCREEN_TEXT",
                    observedAt = "2027-01-01T00:00:00Z",
                    payload = buildJsonObject { put("screenshot_path", pendingPath) },
                )

            val uploadedPending =
                uploadPendingScreenshots(
                    store = store,
                    pending = listOf(pendingEvent),
                    leftoverPathFor = { id -> ScreenScreenshotStore.storageObjectPath(familyId, deviceId, id) },
                    canDeleteLeftover = { id -> id != queuedLaterId },
                    upload = { path, _ ->
                        uploadedPaths.add(path)
                        true
                    },
                )

            assertEquals(setOf(pendingId), uploadedPending)
            assertEquals(3, uploadedPaths.size)
            assertNotNull("pending screenshot must stay cached until event ingest settles", store.readBytes(pendingId))
            assertNotNull("later-batch queued screenshot must stay cached until ingested", store.readBytes(queuedLaterId))
            assertNull("synced leftover screenshot should be deleted once uploaded", store.readBytes(leftoverId))
        } finally {
            dir.deleteRecursively()
        }
    }
}
