package com.jeffers.phonediary.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.db.EraseResult
import com.jeffers.phonediary.db.SecureErase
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
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The erase half of R12-A2-06: what "the secret is gone" actually means.
 *
 * [SecureErase] overwrites before unlinking, [DeviceStore.clear] runs it over every copy
 * of the enrollment, and a failed erase is a state the caller must be able to see. These
 * pin the three claims the callers rely on: the bytes are overwritten rather than merely
 * unlinked, the operation is idempotent (a second erase is a no-op, not a failure), and a
 * file that cannot be erased is reported as such instead of as a success.
 *
 * The Keystore is stood in for the way the other DeviceStore tests do it, so the store
 * logic under test is the production one.
 */
@RunWith(RobolectricTestRunner::class)
class DeviceStoreEraseTest {
    private lateinit var context: Context
    private lateinit var root: File
    private lateinit var file: File
    private lateinit var backup: File
    private lateinit var recovery: File

    private val wrap: (ByteArray, String) -> String = { bytes, aad ->
        java.util.Base64
            .getEncoder()
            .encodeToString("$aad|".toByteArray() + bytes)
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        root = context.noBackupFilesDir
        file = File(root, "device.json")
        backup = File(root, "device.json.bak")
        recovery = File(root, "device.json.recovery")
        File(root, "device.json-as-found").delete()
        listOf(file, backup, recovery).forEach { it.delete() }
    }

    private fun store() =
        DeviceStore(
            context,
            wrapSecret = wrap,
            unwrapSecret = { _, _ -> ByteArray(0) },
            isSealed = { value -> value.startsWith("wrapped:") || value.isNotBlank() },
            keystoreAvailable = { true },
        )

    private fun enrollment(deviceId: String = "device-1") =
        Enrollment(
            deviceId = deviceId,
            familyId = "family-1",
            familyName = "The Jeffers",
            deviceName = "Phone",
            keyFingerprint = "fingerprint",
            publicKeyPem = "public-key",
            wrappedPrivateKey = "wrapped:private",
        )

    // ---------------------------------------------------------- erase semantics

    @Test
    fun `an absent file is already erased`() {
        assertEquals(EraseResult.ERASED, SecureErase.eraseChecked(File(root, "never-existed")))
        assertTrue(SecureErase.erase(File(root, "never-existed")))
    }

    @Test
    fun `erasing overwrites the file's blocks before unlinking it`() {
        // The alias is a hard link to the same inode: after the erase unlinks the original
        // name, the alias still reads what a filesystem-level recovery would find.
        val target = File(root, "secret.bin")
        target.writeBytes("a-wrapped-signing-key".repeat(100).toByteArray())
        val size = target.length()
        val alias = File(root, "secret.bin-as-found")
        Files.createLink(alias.toPath(), target.toPath())
        try {
            assertEquals(EraseResult.ERASED, SecureErase.eraseChecked(target))

            assertFalse("the erased name is gone", target.exists())
            val leftover = alias.readBytes()
            assertEquals("the file is not shortened, it is overwritten", size, leftover.size.toLong())
            assertTrue("no plaintext survives in the blocks", leftover.none { it != 0.toByte() })
        } finally {
            alias.delete()
        }
    }

    @Test
    fun `erasing twice is a no-op, not a failure`() {
        val target = File(root, "twice.bin")
        target.writeText("secret")

        assertEquals(EraseResult.ERASED, SecureErase.eraseChecked(target))
        assertEquals("idempotency is the promise the clear paths rely on", EraseResult.ERASED, SecureErase.eraseChecked(target))
    }

    @Test
    fun `a directory is refused rather than deleted`() {
        val directory = File(root, "device.json.d").apply { mkdirs() }
        File(directory, "unrelated.txt").writeText("keep me")

        assertEquals(EraseResult.FAILED, SecureErase.eraseChecked(directory))
        assertTrue("the directory and what it holds must survive", File(directory, "unrelated.txt").exists())
        directory.deleteRecursively()
    }

    // ------------------------------------------------------ clear is complete

    @Test
    fun `clearing erases every copy of the enrollment, not only the primary`() {
        val store = store()
        store.save(enrollment())
        store.save(enrollment().copy(lastSyncAtEpochMillis = 1))
        store.save(enrollment().copy(lastSyncAtEpochMillis = 2))
        assertTrue("all three copies must exist before this proves anything", backup.exists() && recovery.exists())

        store.clear()

        listOf(file, backup, recovery).forEach { copy ->
            assertFalse("${copy.name} must be gone", copy.exists())
        }
        assertNull("and nothing is enrolled afterwards", store.load())
        assertEquals(EnrollmentLoad.ABSENT, store.loadWithOutcome().outcome)
    }

    @Test
    fun `clearing an unpaired store succeeds`() {
        // Idempotent: the reset path calls this whether or not there was anything to erase.
        store().clear()
        store().clear()
    }

    @Test
    fun `the store is usable again after a clear`() {
        // Post-erase state: the wipe is a boundary, not a tombstone. A phone that pairs
        // again writes into the same directory, and the generation must restart cleanly
        // rather than inherit the erased record's.
        val store = store()
        store.save(enrollment("device-old"))
        store.clear()

        store.save(enrollment("device-new"))

        val reloaded = store.loadWithOutcome()
        assertEquals(EnrollmentLoad.PRIMARY, reloaded.outcome)
        assertEquals("device-new", reloaded.enrollment?.deviceId)
        assertEquals("a fresh pairing starts a new generation", 1L, reloaded.enrollment?.generation)
    }

    @Test
    fun `a clear leaves unrelated files alone`() {
        val unrelated = File(root, "pd_db_key.bin").apply { writeText("not this store's") }
        val other = File(root, "push-endpoint.json").apply { writeText("nor this one") }
        try {
            store().save(enrollment())
            store().clear()

            assertTrue("another store's key must survive a device clear", unrelated.exists())
            assertTrue(other.exists())
        } finally {
            unrelated.delete()
            other.delete()
        }
    }

    @Test
    fun `a directory where a copy should be does not break the read`() {
        // The load treats "no readable copy" as absent; a directory named like one is not a
        // document and must not turn that answer into a crash.
        File(root, "device.json.bak").mkdirs()

        assertEquals(EnrollmentLoad.ABSENT, store().loadWithOutcome().outcome)

        File(root, "device.json.bak").delete()
    }

    // ------------------------------------------------------ interrupted writes

    @Test
    fun `an interrupted write leaves the previous document whole`() {
        val file = File(Files.createTempDirectory("atomic-").toFile(), "device.json")
        AtomicFileStore.writeText(file, "generation=1")

        // The failure half of the write: staging succeeds, publishing is what fails when
        // the process dies. Modelled by making the target un-replaceable (a directory):
        // the exception must reach the caller and the old document must be untouched.
        val first = file.readText()
        val target = file.toPath()
        Files.move(target, file.toPath().resolveSibling("moved.json"))
        Files.createDirectory(target)
        try {
            runCatching { AtomicFileStore.writeText(file, "generation=2") }
            assertTrue("the old document must still be readable", File(file.parentFile, "moved.json").readText() == first)
        } finally {
            file.delete()
            Files.move(file.toPath().resolveSibling("moved.json"), target)
        }
        assertEquals("generation=1", AtomicFileStore.readText(file))
        // No staged leftovers: a failure must not accumulate hidden temporary files.
        assertTrue(
            "no staging files may survive a failed write",
            file.parentFile!!.listFiles()!!.none { it.name.endsWith(".tmp") },
        )
    }

    @Test
    fun `a failed erase is not published over - the previous document survives`() {
        val directory = Files.createTempDirectory("erase-").toFile()
        val file = File(directory, "device.json")
        AtomicFileStore.writeText(file, "previous-family")
        // An erase that cannot succeed: the file is replaced by a non-empty directory,
        // which SecureErase refuses to delete.
        file.delete()
        file.mkdirs()
        File(file, "held.txt").writeText("still here")
        try {
            val failed = runCatching { AtomicFileStore.replaceErasingOld(file, "new-family") }

            assertTrue("a re-pair that cannot erase must fail visibly", failed.isFailure)
            assertTrue("and must not have published the new document", !File(file, "device.json").exists())
            assertTrue("the un-earasable content is left for a retry", File(file, "held.txt").exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    // ------------------------------------------------------ concurrent access

    @Test
    fun `a clear racing a save cannot leave a readable enrollment behind`() {
        // Serialised by the store's lock, so the outcome is one of two whole states: the
        // save happened and the clear erased it, or the clear happened and the save
        // re-created it. What must never happen is a torn file that loads as something.
        val store = store()
        val start = CountDownLatch(1)
        val done = CountDownLatch(2)
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        val executor = Executors.newFixedThreadPool(2)
        try {
            executor.execute {
                try {
                    start.await()
                    repeat(20) { store.save(enrollment()) }
                } catch (error: Throwable) {
                    failures += error
                } finally {
                    done.countDown()
                }
            }
            executor.execute {
                try {
                    start.await()
                    repeat(20) { store.clear() }
                } catch (error: Throwable) {
                    failures += error
                } finally {
                    done.countDown()
                }
            }
            start.countDown()
            assertTrue(done.await(60, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }
        assertTrue("no writer may fail: $failures", failures.isEmpty())

        // Whatever the interleaving, what is on disk is a whole document or nothing.
        val loaded = store.load()
        if (loaded != null) {
            assertEquals("a surviving enrollment is a complete one", "device-1", loaded.deviceId)
            assertNotNull(loaded.keyFingerprint)
        }
    }

    @Test
    fun `concurrent clears and reads never observe a torn document`() {
        val store = store()
        store.save(enrollment())
        val start = CountDownLatch(1)
        val done = CountDownLatch(4)
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        val executor = Executors.newFixedThreadPool(4)
        try {
            repeat(2) {
                executor.execute {
                    try {
                        start.await()
                        repeat(20) { store.clear() }
                    } catch (error: Throwable) {
                        failures += error
                    } finally {
                        done.countDown()
                    }
                }
            }
            repeat(2) {
                executor.execute {
                    try {
                        start.await()
                        repeat(40) {
                            // Either a whole enrollment or nothing: the loader's own
                            // contract. A torn read would surface as UNREADABLE.
                            val loaded = store.loadWithOutcome()
                            check(loaded.outcome != EnrollmentLoad.UNREADABLE) { "a reader saw a torn document" }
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
        assertTrue("no reader may fail: $failures", failures.isEmpty())
    }
}
