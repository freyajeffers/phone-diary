package com.jeffers.phonediary.data

import com.jeffers.phonediary.db.SecureErase
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Process-local locking and crash-safe replacement for small JSON stores.
 *
 * A read-modify-write must hold the same lock for its whole duration. Each new
 * value is written to a sibling temporary file, flushed to disk, and atomically
 * renamed over the old value so readers see either complete JSON document.
 */
object AtomicFileStore {
    private val locks = ConcurrentHashMap<String, ReentrantLock>()

    fun <T> withLock(
        file: File,
        action: () -> T,
    ): T = lockFor(file).withLock(action)

    fun readText(file: File): String? = withLock(file) { readTextLocked(file) }

    fun writeText(
        file: File,
        content: String,
    ) {
        withLock(file) { writeTextLocked(file, content) }
    }

    fun delete(file: File): Boolean = withLock(file) { file.delete() }

    fun readTextLocked(file: File): String? = if (file.exists()) file.readText(Charsets.UTF_8) else null

    fun writeTextLocked(
        file: File,
        content: String,
    ) {
        val staged = stageLocked(file, content)
        try {
            moveIntoPlace(staged, file)
        } finally {
            if (staged.exists()) staged.delete()
        }
    }

    /**
     * Replaces [file] with [content], destroying what the file held first.
     *
     * [writeText] renames a staged document over the old one, which releases the old file's
     * blocks without touching them: anything that can read the filesystem can still find the
     * previous document in them. For an ordinary save that is the same record being updated —
     * but on a re-pair the document being replaced belongs to a *different* family, and its
     * wrapped signing key and session tokens are that family's (R12-A2-06). A plain rename
     * leaves them behind on a phone that is now somebody else's.
     *
     * The order is staged, erased, published: the new document is fully written and flushed
     * before the old one is destroyed, so the expensive half cannot cost the write. A crash
     * between the two leaves the staged file, which [readText] does not read — a re-pair is
     * then simply repeated, which is the one operation where an unpaired phone is expected.
     */
    fun replaceErasingOld(
        file: File,
        content: String,
    ) {
        withLock(file) {
            val staged = stageLocked(file, content)
            try {
                SecureErase.erase(file)
                moveIntoPlace(staged, file)
            } finally {
                if (staged.exists()) staged.delete()
            }
        }
    }

    /** Writes [content] to a flushed sibling temporary file and hands it back. */
    private fun stageLocked(
        file: File,
        content: String,
    ): File {
        val parent = file.parentFile ?: throw IOException("file has no parent: $file")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("could not create parent directory: $parent")
        }

        val temporary = File.createTempFile(".${file.name}.", ".tmp", parent)
        try {
            FileOutputStream(temporary).use { output ->
                output.write(content.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
        } catch (error: IOException) {
            temporary.delete()
            throw error
        }
        return temporary
    }

    private fun moveIntoPlace(
        temporary: File,
        target: File,
    ) {
        try {
            Files.move(
                temporary.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (error: AtomicMoveNotSupportedException) {
            renameIntoPlace(temporary, target, error)
        } catch (error: FileAlreadyExistsException) {
            renameIntoPlace(temporary, target, error)
        } catch (_: UnsupportedOperationException) {
            renameIntoPlace(temporary, target, null)
        }
    }

    private fun renameIntoPlace(
        temporary: File,
        target: File,
        cause: IOException?,
    ) {
        if (!temporary.renameTo(target)) {
            throw IOException("could not atomically replace $target", cause)
        }
    }

    private fun lockFor(file: File): ReentrantLock {
        val key = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
        return locks.computeIfAbsent(key) { ReentrantLock() }
    }
}
