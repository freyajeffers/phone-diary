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

    // --------------------------------- (3b) the corruption path, named instead of implied

    /**
     * The card's third criterion, stated as the setup screen reads it: a record that exists
     * but cannot be read is not a fresh install, and the read that recovers it says so.
     */
    @Test
    fun `an unreadable record reports corruption, not a fresh install`() {
        file.parentFile?.mkdirs()
        file.writeText("{\"deviceId\":\"device-1\",")

        val loaded = store().loadWithOutcome()

        assertEquals(EnrollmentLoad.UNREADABLE, loaded.outcome)
        assertNull(loaded.enrollment)
        assertTrue("the record is kept for repair", file.exists())
    }

    @Test
    fun `nothing stored reports an absent enrollment`() {
        val loaded = store().loadWithOutcome()

        assertEquals(EnrollmentLoad.ABSENT, loaded.outcome)
        assertNull(loaded.enrollment)
    }

    @Test
    fun `a recovered copy is reported as recovered, with the same device id`() {
        val store = store()
        store.save(enrollment())
        store.save(enrollment().copy(lastSyncAtEpochMillis = 5))
        file.writeText("torn")

        val loaded = store.loadWithOutcome()

        assertEquals(EnrollmentLoad.RECOVERED, loaded.outcome)
        assertEquals("device-1", loaded.enrollment?.deviceId)
        // The next read is the primary again: the recovery was written back.
        assertEquals(EnrollmentLoad.PRIMARY, store.loadWithOutcome().outcome)
    }

    @Test
    fun `a healthy primary reports itself as the primary`() {
        store().save(enrollment())

        val loaded = store().loadWithOutcome()

        assertEquals(EnrollmentLoad.PRIMARY, loaded.outcome)
        assertNotNull(loaded.enrollment)
    }

    /**
     * A document that parses but whose secrets the Keystore can no longer open: the record
     * is there, so this is not a fresh install, but the session in it is unusable and must
     * be reported as such rather than shown as a healthy phone.
     */
    @Test
    fun `a record whose wrapped secrets cannot be opened loads as a record with an unusable session`() {
        store().save(enrollment())
        // A store whose unwrap refuses everything stands in for a lost Keystore key.
        val lockedOut =
            DeviceStore(
                context,
                wrapSecret = wrap,
                unwrapSecret = { _, _ -> throw IllegalStateException("keystore entry is gone") },
                isSealed = sealed,
                keystoreAvailable = { true },
            )

        val loaded = lockedOut.loadWithOutcome()

        assertNotNull("the record exists; it must not read as a fresh install", loaded.enrollment)
        assertEquals("and it is the remembered device", "device-1", loaded.enrollment?.deviceId)
        assertEquals(
            "its session cannot be used or renewed",
            "missing_access_token",
            loaded.enrollment?.toSession()?.missingToken(),
        )
        assertTrue("nothing was deleted", file.exists())
    }

    private fun File.toEnrollment(): Enrollment? =
        runCatching {
            kotlinx.serialization.json.Json
                .decodeFromString(Enrollment.serializer(), readText())
        }.getOrNull()

    // --------------------------------------------- (4) a parent-authorized recovery

    /**
     * Recovery is continuity: the device row, the family, the cached policy revision and
     * everything else in the record stay, and only the session and key material change.
     */
    @Test
    fun `a recovery keeps the device identity and local state and re-binds the session`() {
        val store = store()
        store.save(
            enrollment().copy(
                policyRevision = 7,
                graduationAt = "2028-06-01",
                lastSyncAtEpochMillis = 1_234,
            ),
        )

        val recovered =
            store.applyRecovery(
                deviceId = "device-1",
                familyId = "family-1",
                familyName = "The Jeffers",
                deviceName = "Recovered phone",
                keyFingerprint = "recovered-fingerprint",
                publicKeyPem = "recovered-public-key",
                hardwareKeyAlias = "pd_device_recovered",
                accessToken = "recovered-access",
                refreshToken = "recovered-refresh",
                expiresAt = 7_000,
            )

        assertNotNull("a matching recovery must be applied", recovered)
        val after = store.load()!!
        assertEquals("the device row must survive", "device-1", after.deviceId)
        assertEquals("the family must survive", "family-1", after.familyId)
        assertEquals("the cached policy revision must survive", 7, after.policyRevision)
        assertEquals("the graduation latch must survive", "2028-06-01", after.graduationAt)
        assertEquals("the last sync mark must survive", 1_234, after.lastSyncAtEpochMillis)
        assertEquals("the key is re-bound", "recovered-fingerprint", after.keyFingerprint)
        assertEquals("pd_device_recovered", after.hardwareKeyAlias)
        assertEquals("the session is re-bound", "recovered-access", after.accessToken)
        assertEquals("recovered-refresh", after.refreshToken)
        assertEquals(7_000L, after.expiresAtEpochSeconds)
        assertEquals("the name is what the parent's code named", "Recovered phone", after.deviceName)
    }

    @Test
    fun `a recovery clears a stale sync problem, because the session it named is gone`() {
        val store = store()
        store.save(enrollment())
        store.markSyncProblem("REAUTH_REQUIRED", epochMillis = 5)

        store.applyRecovery(
            deviceId = "device-1",
            familyId = "family-1",
            familyName = "The Jeffers",
            deviceName = "Phone",
            keyFingerprint = "fp",
            publicKeyPem = "pem",
            hardwareKeyAlias = "pd_device_1",
            accessToken = "access",
            refreshToken = "refresh",
            expiresAt = 1,
        )

        assertEquals("", store.load()!!.syncProblem)
    }

    /**
     * The server's answer is the code's target, and the phone's record is the phone's.
     * When they disagree, nothing is written: a recovery that adopted the answer would
     * move this phone's diary under another device's identity.
     */
    @Test
    fun `a recovery naming another device or family is refused and changes nothing`() {
        val store = store()
        store.save(enrollment())
        val before = file.readText()

        val otherDevice =
            store.applyRecovery(
                deviceId = "device-other",
                familyId = "family-1",
                familyName = "The Jeffers",
                deviceName = "Phone",
                keyFingerprint = "fp",
                publicKeyPem = "pem",
                hardwareKeyAlias = "pd_device_1",
                accessToken = "access",
                refreshToken = "refresh",
                expiresAt = 1,
            )
        val otherFamily =
            store.applyRecovery(
                deviceId = "device-1",
                familyId = "family-other",
                familyName = "Another family",
                deviceName = "Phone",
                keyFingerprint = "fp",
                publicKeyPem = "pem",
                hardwareKeyAlias = "pd_device_1",
                accessToken = "access",
                refreshToken = "refresh",
                expiresAt = 1,
            )

        assertNull("a cross-device answer must be refused", otherDevice)
        assertNull("a cross-family answer must be refused", otherFamily)
        assertEquals("a refused recovery must not write", before, file.readText())
        assertEquals("device-1", store.load()!!.deviceId)
    }

    @Test
    fun `a recovery with an unrenewable session is refused before anything is written`() {
        val store = store()
        // A stored record with no refresh token: nothing could renew the session recovery
        // would replace it with.
        store.save(enrollment().copy(refreshToken = null))
        val before = file.readText()

        val failed =
            runCatching {
                store.applyRecovery(
                    deviceId = "device-1",
                    familyId = "family-1",
                    familyName = "The Jeffers",
                    deviceName = "Phone",
                    keyFingerprint = "fp",
                    publicKeyPem = "pem",
                    hardwareKeyAlias = "pd_device_1",
                    accessToken = "access-only",
                    refreshToken = null,
                    expiresAt = 1,
                )
            }

        assertTrue("a session that cannot be renewed must be refused", failed.isFailure)
        assertEquals("nothing may be written", before, file.readText())
    }

    @Test
    fun `a recovery with no stored enrollment writes nothing`() {
        val store = store()

        val recovered =
            store.applyRecovery(
                deviceId = "device-1",
                familyId = "family-1",
                familyName = "The Jeffers",
                deviceName = "Phone",
                keyFingerprint = "fp",
                publicKeyPem = "pem",
                hardwareKeyAlias = "pd_device_1",
                accessToken = "access",
                refreshToken = "refresh",
                expiresAt = 1,
            )

        assertNull("there is nothing to recover in place", recovered)
        assertFalse("no file may be created", file.exists())
    }
}
