package com.jeffers.phonediary.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/**
 * Root enumeration, the cap, and what a walk refuses to report.
 *
 * The collector's Android half is a permission check and an append; everything the card
 * promises about *what gets enumerated* is decided by [FileRoots] and [FileInventory.walk],
 * which take a lister and a root list so a temp directory can stand in for a phone.
 */
class FileRootsTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun root(
        name: String,
        dir: File,
    ) = FileRoots.Root(dir, name)

    @Test
    fun `shared storage and each top-level folder are separate roots`() {
        val shared = temp.newFolder("0")
        File(shared, "Download").mkdirs()
        File(shared, "Documents").mkdirs()
        File(shared, "DCIM").mkdirs()
        File(shared, "top-level-file.txt").writeText("x")

        val roots = FileRoots.readableRoots(shared = shared)

        assertEquals(
            listOf("DCIM", "Documents", "Download", "Shared"),
            roots.map { it.label }.sorted(),
        )
        // The loose file at the top is not a root of its own: it is reached by walking Shared.
        assertTrue(roots.none { it.dir.name == "top-level-file.txt" })
    }

    @Test
    fun `an unreadable or absent root is dropped, not returned and failed on later`() {
        val shared = temp.newFolder("0")
        val readable = File(shared, "Download").apply { mkdirs() }
        val unreadable = File(shared, "Private").apply { mkdirs() }

        val roots =
            FileRoots.readableRoots(
                shared = shared,
                readable = { it.isDirectory && it != unreadable && it != shared },
            )

        assertEquals(listOf(readable), roots.map { it.dir })
    }

    @Test
    fun `two roots resolving to one directory are walked once`() {
        val shared = temp.newFolder("0")
        val target = File(shared, "real").apply { mkdirs() }
        val link = File(shared, "alias")
        // No symlink support in this filesystem: nothing to prove.
        assumeTrue(runCatching { Files.createSymbolicLink(link.toPath(), target.toPath()) }.isSuccess)

        val roots =
            FileRoots.readableRoots(
                shared = null,
                extra = listOf(root("real", target), root("alias", link)),
            )

        assertEquals("one canonical directory is one root", 1, roots.size)
    }

    @Test
    fun `a relative path keeps the root's label so two files of one name stay distinct`() {
        val shared = temp.newFolder("0")
        val downloads = File(shared, "Download").apply { mkdirs() }
        val documents = File(shared, "Documents").apply { mkdirs() }
        val a = File(downloads, "report.pdf").apply { writeText("a") }
        val b = File(documents, "report.pdf").apply { writeText("b") }

        assertEquals(
            "Download/report.pdf",
            FileRoots.relativePath(root("Download", downloads), a),
        )
        assertEquals(
            "Documents/report.pdf",
            FileRoots.relativePath(root("Documents", documents), b),
        )
    }

    @Test
    fun `the walk covers every root, not only the first`() {
        val one = temp.newFolder("Download").apply { File(this, "a.txt").writeText("a") }
        val two = temp.newFolder("Documents").apply { File(this, "b.txt").writeText("b") }

        val entries = FileInventory.walk(roots = listOf(root("Download", one), root("Documents", two)))

        assertTrue(entries.any { it.relativePath == "Download/a.txt" })
        assertTrue(entries.any { it.relativePath == "Documents/b.txt" })
    }

    @Test
    fun `the cap is exact and stops the walk`() {
        val shared = temp.newFolder("0")
        repeat(30) { index -> File(shared, "file-%02d.txt".format(index)).writeText("x") }

        val entries = FileInventory.walk(roots = listOf(root("Shared", shared)), maxEntries = 10)

        assertEquals(10, entries.size)
    }

    @Test
    fun `the same tree yields the same entries every run`() {
        val shared = temp.newFolder("0")
        listOf("c.txt", "a.txt", "b.txt").forEach { name -> File(shared, name).writeText("x") }

        val first = FileInventory.walk(roots = listOf(root("Shared", shared))).map { it.relativePath }
        val second = FileInventory.walk(roots = listOf(root("Shared", shared))).map { it.relativePath }

        assertEquals(first, second)
        assertEquals(listOf("Shared", "Shared/a.txt", "Shared/b.txt", "Shared/c.txt"), first)
    }

    @Test
    fun `an excluded directory is neither reported nor walked`() {
        val shared = temp.newFolder("0")
        val own = File(shared, "files").apply { mkdirs() }
        File(own, "secret.txt").writeText("x")
        File(shared, "kept.txt").writeText("x")

        val entries =
            FileInventory.walk(
                roots = listOf(root("Shared", shared)),
                exclude = { it == own },
            )

        assertFalse(entries.any { it.relativePath.contains("files") })
        assertTrue(entries.any { it.relativePath == "Shared/kept.txt" })
    }

    @Test
    fun `a directory the platform refuses is reported as itself, and its siblings still walked`() {
        val shared = temp.newFolder("0")
        val refused = File(shared, "refused").apply { mkdirs() }
        File(shared, "readable.txt").writeText("x")

        val entries =
            FileInventory.walk(
                roots = listOf(root("Shared", shared)),
                list = { dir -> if (dir == refused) null else dir.listFiles() },
            )

        assertTrue(
            "the refused folder is a fact about itself, not a reason to lose the rest",
            entries.any { it.relativePath == "Shared/refused" && it.isDirectory },
        )
        assertTrue(entries.any { it.relativePath == "Shared/readable.txt" })
    }

    @Test
    fun `entries carry metadata only, with no content field and no hash`() {
        val shared = temp.newFolder("0")
        val file = File(shared, "notes.txt").apply { writeText("hello") }

        val entry = FileInventory.walk(roots = listOf(root("Shared", shared))).first { !it.isDirectory }

        assertEquals("notes.txt", entry.fileName)
        assertEquals("Shared/notes.txt", entry.relativePath)
        assertEquals(5L, entry.sizeBytes)
        assertEquals("text/plain", entry.mimeType)
        assertTrue(entry.modifiedAt != null)
        assertFalse(entry.isDirectory)
        // The payload the server receives: metadata keys only, never file content.
        assertEquals(
            setOf("file_name", "relative_path", "size_bytes", "mime_type", "modified_at", "is_directory"),
            entry.payload().keys,
        )
        assertEquals("the file itself was never modified by the walk", "hello", file.readText())
    }

    @Test
    fun `long names and paths are bounded rather than refused`() {
        val shared = temp.newFolder("0")
        val name = "n".repeat(400) + ".txt"
        File(shared, name.take(250)).writeText("x")

        val entry = FileInventory.walk(roots = listOf(root("Shared", shared))).first { !it.isDirectory }

        assertEquals(FileInventory.MAX_NAME_CHARS, entry.fileName.length)
        assertTrue(entry.relativePath.length <= FileInventory.MAX_PATH_CHARS)
    }

    @Test
    fun `the event carries the file_system consent category and the server's event type`() {
        val entry =
            FileInventory.Entry(
                fileName = "a.txt",
                relativePath = "Download/a.txt",
                sizeBytes = 1L,
                mimeType = "text/plain",
                modifiedAt = 1L,
                isDirectory = false,
            )

        val event = FileInventory.event(entry, observedAt = "2026-12-19T00:00:00Z", eventId = "e-1")

        assertEquals("FILE_INVENTORY", event.eventType)
        assertEquals("file_system", event.consentCategory)
        assertEquals("e-1", event.eventId)
        assertEquals("2026-12-19T00:00:00Z", event.observedAt)
        assertEquals("Download/a.txt", event.payload["relative_path"]?.toString()?.trim('"'))
    }
}
