package com.jeffers.phonediary.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.security.VaultDomains
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * KB-S0-4A3 / t_83f1f107: the enrollment survives a crash, a stale writer and a torn file.
 *
 * The three acceptance criteria of the card, each as a deterministic JVM test:
 *
 *  1. a torn/partial file on disk loads the last valid enrollment instead of showing setup;
 *  2. two interleaved concurrent saves keep the newest state with no lost update;
 *  3. a serialize/deserialize round trip (a simulated process restart) keeps the
 *     enrollment and its `device_id`.
 *
 * The Keystore is stood in for exactly as in [DeviceStoreTokensTest] (`label|plaintext`
 * base64), so the wrapping is real code and the failures are real failures of this store
 * rather than of Robolectric's missing provider.
 */
@RunWith(RobolectricTestRunner::class)
class DeviceStoreRecoveryTest {
    private lateinit var context: Context
    private lateinit var file: File
    private lateinit var backup: File
    private lateinit var recovery: File

    private val wrap: (ByteArray, String) -> String = { bytes, aad ->
        java.util.Base64
            .getEncoder()
            .encodeToString("$aad|".toByteArray() + bytes)
    }
    private val unwrap: (String, String) -> ByteArray = { stored, aad ->
        val raw =
            java.util.Base64
                .getDecoder()
                .decode(stored)
        val prefix = "$aad|".toByteArray()
        require(raw.size > prefix.size && raw.copyOfRange(0, prefix.size).contentEquals(prefix)) {
            "ciphertext was written for a different slot"
        }
        raw.copyOfRange(prefix.size, raw.size)
    }

    /** The fake seal writes `label|plaintext`, so this is the same "is it sealed" rule. */
    private val sealed: (String) -> Boolean = { value ->
        runCatching {
            val raw =
                java.util.Base64
                    .getDecoder()
                    .decode(value)
            String(raw, Charsets.UTF_8).substringBefore('|').startsWith("device_state/")
        }.getOrDefault(false)
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val root = context.noBackupFilesDir
        file = File(root, "device.json")
        backup = File(root, "device.json.bak")
        recovery = File(root, "device.json.recovery")
        listOf(file, backup, recovery).forEach { it.delete() }
    }

    private fun store() =
        DeviceStore(
            context,
            wrapSecret = wrap,
            unwrapSecret = unwrap,
            isSealed = sealed,
            keystoreAvailable = { true },
        )

    private fun enrollment(deviceId: String = "device-1") =
        Enrollment(
            deviceId = deviceId,
            familyId = "family-1",
            familyName = "The Jeffers",
            deviceName = "Phone",
            keyFingerprint = "fingerprint-$deviceId",
            publicKeyPem = "public-key",
            // A sealed value, like the real Keystore produces: an unsealed one would make
            // every read look like a migration and rewrite the file.
            wrappedPrivateKey = wrap(byteArrayOf(1, 2, 3), VaultDomains.DEVICE_PRIVATE_KEY),
            accessToken = "access-token",
            refreshToken = "refresh-token",
        )

    // ------------------------------------------------------------------ (1) torn file

    @Test
    fun `a torn primary loads the last valid enrollment instead of setup`() {
        val store = store()
        store.save(enrollment())
        // One more save so .bak holds the previous generation of a real record.
        store.save(enrollment().copy(lastSyncAtEpochMillis = 99))
        assertTrue("the backup copy must exist before this proves anything", backup.exists())

        // A crash mid-write, or a filesystem that lost the tail: half a JSON document.
        val whole = file.readText()
        file.writeText(whole.substring(0, whole.length / 2))

        val loaded = store.load()

        assertNotNull("a torn primary must not read as 'never paired'", loaded)
        assertEquals("device-1", loaded!!.deviceId)
        assertEquals("family-1", loaded.familyId)
        assertTrue("the recovered record still carries its key", loaded.wrappedPrivateKey.isNotBlank())
    }

    @Test
    fun `a torn primary and a torn backup load the third copy`() {
        val store = store()
        store.save(enrollment())
        store.save(enrollment().copy(lastSyncAtEpochMillis = 1))
        store.save(enrollment().copy(lastSyncAtEpochMillis = 2))
        assertTrue("the third copy must exist", recovery.exists())

        file.writeText("{\"deviceId\":\"device-1\",\"family")
        backup.writeText("not json at all")

        val loaded = store.load()

        assertNotNull("two unreadable copies must still recover the enrollment", loaded)
        assertEquals("device-1", loaded!!.deviceId)
    }

    @Test
    fun `a stale but valid primary does not shadow a newer backup`() {
        val store = store()
        store.save(enrollment())
        val stale = file.readText()
        store.save(enrollment().copy(lastSyncAtEpochMillis = 99))
        // The primary is rolled back to the older document while the backup holds the newest:
        // a first-readable-wins load would return the stale one and call it current.
        backup.writeText(file.readText())
        file.writeText(stale)

        val loaded = store.load()

        assertEquals("the newest readable generation must win", 99L, loaded?.lastSyncAtEpochMillis)
    }

    @Test
    fun `an unreadable record is never deleted by a failed load`() {
        file.parentFile?.mkdirs()
        file.writeText("{\"deviceId\":\"device-1\",")

        assertNull(store().load())

        assertTrue("a transient read failure must leave the record for the next attempt", file.exists())
        assertEquals("{\"deviceId\":\"device-1\",", file.readText())
    }

    @Test
    fun `recovering from a copy does not re-create the install id`() {
        val installPrefs = context.getSharedPreferences("install", Context.MODE_PRIVATE)
        installPrefs.edit().clear().commit()
        val installId = InstallId.of(context)

        val store = store()
        store.save(enrollment())
        store.save(enrollment().copy(lastSyncAtEpochMillis = 1))
        file.writeText("torn")

        assertNotNull(store.load())

        assertEquals(
            "recovery must not touch the installation identity",
            installId,
            installPrefs.getString("install_id", null),
        )
    }

    // ------------------------------------------------- (2) interleaved concurrent saves

    @Test
    fun `two interleaved saves keep both changes and the newest state wins`() {
        val store = store()
        store.save(enrollment())

        // Interleaved: the session rotation lands, then a sync records its result. Each is
        // a read-modify-write, so neither may undo the other.
        store.updateSession(accessToken = "rotated-access", refreshToken = "rotated-refresh", expiresAt = 5_000)
        store.markSynced(epochMillis = 123L, policyRevision = 7)

        val after = store.load()!!
        assertEquals("the rotated session must not be lost", "rotated-access", after.accessToken)
        assertEquals("rotated-refresh", after.refreshToken)
        assertEquals("the sync note must not be lost either", 123L, after.lastSyncAtEpochMillis)
        assertEquals(7, after.policyRevision)
    }

    @Test
    fun `a stale snapshot save cannot overwrite a newer enrollment`() {
        val store = store()
        store.save(enrollment())
        val stale = store.load()!!

        store.updateSession(accessToken = "newer-access", refreshToken = "newer-refresh", expiresAt = 9_000)

        // The stale caller writes its whole document back: refused, because disk moved on.
        store.save(stale)

        val after = store.load()!!
        assertEquals("the newer session must survive the stale write", "newer-access", after.accessToken)
    }

    @Test
    fun `a rename applies to the current record, not to the caller's snapshot`() {
        val store = store()
        store.save(enrollment())
        store.markSyncProblem("REAUTH_REQUIRED", epochMillis = 1)

        store.rename("Renamed")

        val after = store.load()!!
        assertEquals("Renamed", after.deviceName)
        assertEquals("the rename must not undo the newer problem note", "REAUTH_REQUIRED", after.syncProblem)
    }

    @Test
    fun `concurrent updateSession calls leave one coherent session`() {
        val store = store()
        store.save(enrollment())
        val threads = 4
        val perThread = 10
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        val done = CountDownLatch(threads)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(threads)
        try {
            repeat(threads) { worker ->
                executor.execute {
                    try {
                        start.await()
                        repeat(perThread) { sequence ->
                            val expires = 1_000L + worker * 100L + sequence
                            store.updateSession("access-$expires", "refresh-$expires", expires)
                        }
                    } catch (error: Throwable) {
                        failures += error
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue(done.await(60, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }
        assertTrue("no writer may fail: $failures", failures.isEmpty())

        val after = store.load()!!
        // Whatever won, the record must be one writer's complete pair, not a mix of two.
        assertEquals(after.expiresAtEpochSeconds, after.accessToken.removePrefix("access-").toLong())
        assertEquals(after.expiresAtEpochSeconds, after.refreshToken!!.removePrefix("refresh-").toLong())
        assertTrue("the backup copy still holds a real record", backup.exists())
    }

    // ------------------------------------------------ (3) simulated process restart

    @Test
    fun `a restart keeps the enrollment and the device id`() {
        store().save(enrollment())
        store().updateSession(accessToken = "persisted-access", refreshToken = "persisted-refresh", expiresAt = 4_200)

        // A new DeviceStore instance over the same directory is what a process restart
        // sees: nothing is carried in memory.
        val restarted = store().load()

        assertNotNull(restarted)
        assertEquals("device-1", restarted!!.deviceId)
        assertEquals("family-1", restarted.familyId)
        assertEquals("persisted-access", restarted.accessToken)
        assertEquals("persisted-refresh", restarted.refreshToken)
        assertEquals(4_200L, restarted.expiresAtEpochSeconds)
    }

    @Test
    fun `a restart after recovering from a torn file keeps the device id`() {
        val store = store()
        store.save(enrollment())
        store.save(enrollment().copy(lastSyncAtEpochMillis = 5))
        file.writeText("{\"deviceId\":")

        val recovered = store.load()
        assertEquals("device-1", recovered?.deviceId)

        // The recovery was written back, so the next process reads a whole document with
        // the same device id rather than having to recover again.
        val restarted = store().load()
        assertEquals("device-1", restarted?.deviceId)
        assertEquals("the primary is whole again", "device-1", file.toEnrollment()?.deviceId)
    }

    @Test
    fun `a save that replaces another phone starts a new generation and erases the copies`() {
        val store = store()
        store.save(enrollment("device-old"))
        store.save(enrollment("device-old").copy(lastSyncAtEpochMillis = 1))
        assertTrue(backup.exists())

        store.save(enrollment("device-new"))

        val loaded = store.load()!!
        assertEquals("device-new", loaded.deviceId)
        assertFalse("the previous phone's backup must be erased", backup.exists())
        assertFalse("the previous phone's third copy must be erased", recovery.exists())
    }

    private fun File.toEnrollment(): Enrollment? =
        runCatching {
            kotlinx.serialization.json.Json
                .decodeFromString(Enrollment.serializer(), readText())
        }.getOrNull()
}
