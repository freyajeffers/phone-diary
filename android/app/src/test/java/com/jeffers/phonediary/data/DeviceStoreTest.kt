package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

class DeviceStoreTest {
    private val legacyKey = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4))

    @Test
    fun `successful legacy migration wraps the key and removes plaintext`() {
        val legacy = enrollment()

        val migrated =
            migrateLegacyEnrollment(
                stored = legacy,
                canWrap = true,
                wrap = { bytes -> "wrapped:${bytes.joinToString(",")}" },
            )

        assertEquals("wrapped:1,2,3,4", migrated.wrappedPrivateKey)
        assertNull(migrated.privateKeyPkcs8Base64)
    }

    @Test
    fun `failed legacy migration preserves enrollment for a later retry`() {
        val legacy = enrollment()

        val preserved =
            migrateLegacyEnrollment(
                stored = legacy,
                canWrap = true,
                wrap = { error("Keystore temporarily unavailable") },
            )

        assertEquals(legacy, preserved)
        assertTrue(preserved.privateKeyPkcs8Base64 != null)
    }

    @Test
    fun `unavailable wrapping leaves a legacy enrollment visible`() {
        val legacy = enrollment()

        val preserved =
            migrateLegacyEnrollment(
                stored = legacy,
                canWrap = false,
                wrap = { error("must not be called") },
            )

        assertEquals(legacy, preserved)
    }

    @Test
    fun `atomic store readers never observe torn concurrent writes`() {
        val directory = Files.createTempDirectory("device-store-").toFile()
        val file = File(directory, "device.json")
        val failure = AtomicReference<Throwable?>(null)
        val start = CountDownLatch(1)
        val done = CountDownLatch(4)
        val executor = Executors.newFixedThreadPool(4)
        try {
            AtomicFileStore.writeText(file, "revision=0")
            repeat(4) { worker ->
                executor.execute {
                    try {
                        start.await()
                        repeat(100) { revision ->
                            AtomicFileStore.writeText(file, "revision=$worker-$revision")
                            val value = AtomicFileStore.readText(file)
                            check(value?.startsWith("revision=") == true)
                        }
                    } catch (error: Throwable) {
                        failure.compareAndSet(null, error)
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue(done.await(10, java.util.concurrent.TimeUnit.SECONDS))
            failure.get()?.let { throw AssertionError("atomic persistence exposed a torn value", it) }
            assertNotNull(AtomicFileStore.readText(file))
        } finally {
            executor.shutdownNow()
            directory.deleteRecursively()
        }
    }

    private fun enrollment() =
        Enrollment(
            deviceId = "device-1",
            familyId = "family-1",
            keyFingerprint = "fingerprint",
            publicKeyPem = "public-key",
            privateKeyPkcs8Base64 = legacyKey,
            accessToken = "access-token",
        )
}
