package com.jeffers.phonediary.data

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
class CollectionGateCacheTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val hour = 60L * 60L * 1000L
    private val now = 1_796_745_600_000L
    private lateinit var stopFile: File

    @Before
    fun setUp() {
        stopFile = EmergencyStopCollection.fileFor(context)
        context
            .getSharedPreferences("collection_gate", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        if (stopFile.exists()) {
            stopFile.setReadable(true)
            stopFile.deleteRecursively()
        }
        resetDiskReadCount()
    }

    @After
    fun tearDown() {
        if (stopFile.exists()) {
            stopFile.setReadable(true)
            stopFile.deleteRecursively()
        }
    }

    private fun diskReads(): Long {
        val field = EmergencyStopStore::class.java.getDeclaredField("diskReads")
        field.isAccessible = true
        return (field.get(null) as AtomicLong).get()
    }

    private fun resetDiskReadCount() {
        val field = EmergencyStopStore::class.java.getDeclaredField("diskReads")
        field.isAccessible = true
        (field.get(null) as AtomicLong).set(0L)
    }

    @Test
    fun `repeated isOpen calls read disk once while file metadata is unchanged and expire dynamically`() {
        val store = CollectionGateStore(context)
        store.stop(CollectionGate.StopReceipt("cmd-1", now, "parent_stop"))
        resetDiskReadCount()

        assertFalse(store.isOpen(now + hour))
        assertEquals(0L, diskReads())

        // Simulate a cold cache load from disk by modifying mtime to force one read.
        stopFile.setLastModified(stopFile.lastModified() + 5_000L)
        assertFalse(CollectionGateStore(context).isOpen(now + hour))
        assertEquals(1L, diskReads())

        repeat(50) {
            assertFalse(CollectionGateStore(context).isOpen(now + 2 * hour))
        }
        assertEquals("unchanged file must not be re-read from disk", 1L, diskReads())

        // 72-hour stop window expires dynamically via StopVerdict.stoppedAt(nowMs) without re-reading disk.
        assertFalse(CollectionGateStore(context).isOpen(now + 71 * hour))
        assertTrue(CollectionGateStore(context).isOpen(now + 72 * hour))
        assertTrue(CollectionGateStore(context).isOpen(now + 73 * hour))
        assertEquals("window expiration must evaluate dynamically without disk I/O", 1L, diskReads())
    }

    @Test
    fun `stop, stopLocal, resume, and external file modification reload immediately`() {
        val store = CollectionGateStore(context)
        assertTrue(store.isOpen(now))

        store.stop(CollectionGate.StopReceipt("cmd-stop", now, "parent_stop"))
        assertFalse(CollectionGateStore(context).isOpen(now + hour))

        store.resume(CollectionGate.ResumeReceipt("cmd-resume", now + 2 * hour))
        assertTrue(CollectionGateStore(context).isOpen(now + 2 * hour))

        store.stopLocal(nowMs = now + 3 * hour, reason = "local")
        assertFalse(CollectionGateStore(context).isOpen(now + 100 * hour))

        resetDiskReadCount()
        assertFalse(CollectionGateStore(context).isOpen(now + 100 * hour))
        assertEquals(0L, diskReads())

        // External file modification (append a resume line directly to disk).
        val resumeLine =
            """{"signal":"RESUMED","commandId":"cmd-ext","source":"child_resume",""" +
                """"recordedAtMs":${now + 4 * hour},"activatedAtMs":${now + 4 * hour},"expiresAtMs":0,"reason":"ext"}"""
        stopFile.appendText(resumeLine + "\n")
        assertTrue(CollectionGateStore(context).isOpen(now + 4 * hour))
        assertEquals(1L, diskReads())
    }

    @Test
    fun `corrupt and unreadable files fail closed and never serve a stale open verdict`() {
        val store = CollectionGateStore(context)
        store.stop(CollectionGate.StopReceipt("cmd-stop", now, "parent_stop"))
        store.resume(CollectionGate.ResumeReceipt("cmd-resume", now + hour))
        assertTrue(CollectionGateStore(context).isOpen(now + hour))

        // Corrupt line followed by a valid line: must fail closed.
        stopFile.appendText("not-json\n")
        stopFile.appendText(
            """{"signal":"RESUMED","commandId":"cmd-after","source":"child_resume",""" +
                """"recordedAtMs":${now + 2 * hour},"activatedAtMs":${now + 2 * hour},"expiresAtMs":0}""" + "\n",
        )
        assertFalse(CollectionGateStore(context).isOpen(now + 2 * hour))
        assertEquals(
            CollectionGate.Verdict.Blocked(CollectionGate.REASON_UNREADABLE),
            CollectionGateStore(context).decision(now + 2 * hour),
        )

        // Replace file with a directory: unreadable, must fail closed.
        stopFile.delete()
        stopFile.mkdirs()
        assertFalse(CollectionGateStore(context).isOpen(now + 2 * hour))
        assertEquals(
            CollectionGate.Verdict.Blocked(CollectionGate.REASON_UNREADABLE),
            CollectionGateStore(context).decision(now + 2 * hour),
        )

        // Replace directory with an unreadable regular file (chmod 000): must fail closed.
        stopFile.deleteRecursively()
        stopFile.writeText("")
        if (stopFile.setReadable(false)) {
            assertFalse(CollectionGateStore(context).isOpen(now + 2 * hour))
            assertEquals(
                CollectionGate.Verdict.Blocked(CollectionGate.REASON_UNREADABLE),
                CollectionGateStore(context).decision(now + 2 * hour),
            )
            stopFile.setReadable(true)
        }
    }

    @Test
    fun `legacy preference changes are reflected immediately and corrupt legacy schema fails closed`() {
        val prefs = context.getSharedPreferences("collection_gate", Context.MODE_PRIVATE)
        assertTrue(CollectionGateStore(context).isOpen(now))

        prefs
            .edit()
            .putInt("schema", 1)
            .putBoolean("stopped", true)
            .putLong("since", now)
            .putString("command_id", "legacy-1")
            .commit()
        assertFalse(CollectionGateStore(context).isOpen(now + hour))

        prefs
            .edit()
            .putInt("schema", 99)
            .commit()
        assertEquals(
            CollectionGate.Verdict.Blocked(CollectionGate.REASON_UNREADABLE),
            CollectionGateStore(context).decision(now + hour),
        )
    }
}
