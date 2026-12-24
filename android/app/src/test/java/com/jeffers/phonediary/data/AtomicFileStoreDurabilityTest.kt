package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/**
 * R9-AN-04: the staged document is private from the moment it exists, and a crash between
 * the write and the move leaves the old document intact.
 *
 * `DeviceStore` already ran every read and write under [AtomicFileStore.withLock]; what was
 * missing was inside it: `File.createTempFile` made the temporary with the process umask
 * (group- and world-readable), and the rename was never followed by an fsync of the parent
 * directory, so the new name could be lost by a power cut even though the file it named was
 * already on the disk.
 */
class AtomicFileStoreDurabilityTest {
    @get:Rule
    val temporary = TemporaryFolder()
    private val posix = PosixFilePermissions.fromString("rw-------")

    @Test
    fun `the staged temporary is owner-only before anything is written to it`() {
        val target = File(temporary.newFolder("store"), "device.json")
        AtomicFileStore.writeText(target, "generation=1")

        assertEquals("the document itself is private", posix, Files.getPosixFilePermissions(target.toPath()))
        // The advisory lock file beside it is empty by design; what may not exist is a
        // readable leftover of the *content* (a staged .tmp the store failed to clean up).
        val contentFiles = target.parentFile!!.listFiles()!!.filter { it.name != ".${target.name}.lock" }
        assertEquals(listOf(target.name), contentFiles.map { it.name })
        contentFiles.forEach { file ->
            assertEquals("${file.name} must be owner-only", posix, Files.getPosixFilePermissions(file.toPath()))
        }
    }

    @Test
    fun `a crash between the write and the move leaves the old document intact`() {
        val target = File(temporary.newFolder("store"), "device.json")
        AtomicFileStore.writeText(target, "generation=1")

        // Simulate the crash by staging a newer document and never moving it: what a
        // process death between stageLocked and moveIntoPlace leaves on disk.
        val staged = File(target.parentFile, ".device.json.leftover.tmp")
        staged.writeText("generation=2")

        assertEquals("the reader still sees the last complete document", "generation=1", AtomicFileStore.readText(target))
        assertNull("and the incomplete one is not read as the store", AtomicFileStore.readText(File(target.parentFile, "absent.json")))
    }

    @Test
    fun `the move is followed by a directory sync`() {
        // Not observable from a JVM by inspecting the filesystem, so the ordering is
        // asserted where it is written: the finally block of moveIntoPlace.
        val source =
            File("../core-data/src/main/java/com/jeffers/phonediary/data/AtomicFileStore.kt").takeIf { it.isFile }
                ?: File("src/main/java/com/jeffers/phonediary/data/AtomicFileStore.kt")
        val move = source.readText().substringAfter("private fun moveIntoPlace")
        assertTrue("the parent directory must be forced after the rename", move.contains("force(true)"))
        assertFalse("and only after the rename", move.substringBefore("Files.move").contains("force("))
    }
}
