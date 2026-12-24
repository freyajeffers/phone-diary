package com.jeffers.phonediary.data

import com.jeffers.phonediary.db.SecureErase
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Process-local locking and crash-safe replacement for small JSON stores.
 *
 * A read-modify-write must hold the same lock for its whole duration. Each new
 * value is written to a sibling temporary file, flushed to disk, and atomically
 * renamed over the old value so readers see either complete JSON document.
 *
 * "The same lock" is both a [ReentrantLock] and an advisory OS lock on a sibling
 * `.<name>.lock` file: the first orders threads, the second orders processes. A
 * second process of this app (a component with `android:process`, a WorkManager
 * worker running elsewhere, a debug tool) would otherwise read the same
 * enrollment, modify its own copy, and rename it over the newer one, losing a
 * rotated token or a newer enrollment. The OS releases the file lock when the
 * process dies, so a crash cannot leave the store permanently locked.
 */
@Suppress("TooManyFunctions")
object AtomicFileStore {
    private val locks = ConcurrentHashMap<String, ReentrantLock>()

    /** The mode the staged temporary is created with: the owner, and nobody else. */
    private const val OWNER_ONLY = "rw-------"

    fun <T> withLock(
        file: File,
        action: () -> T,
    ): T {
        val key = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
        return locks.computeIfAbsent(key) { ReentrantLock() }.withLock {
            lockAcrossProcesses(file, action)
        }
    }

    fun readText(file: File): String? = withLock(file) { readTextLocked(file) }

    fun writeText(
        file: File,
        content: String,
    ) {
        withLock(file) { writeTextLocked(file, content) }
    }

    fun delete(file: File): Boolean = withLock(file) { file.delete() }

    /**
     * The file's text, or null when there is nothing readable there.
     *
     * A directory named like the store is not a document: reading it would throw, and
     * every caller of this method treats null as "no copy" rather than as a crash.
     */
    fun readTextLocked(file: File): String? = if (file.isFile) file.readText(Charsets.UTF_8) else null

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
     *
     * An erase that fails is not published over: the staged document is dropped and the
     * old file is left exactly as it was, because moving the new document into place would
     * destroy the last chance to overwrite the old one's blocks (they are released by the
     * rename). The re-pair then fails visibly and is retried, which is the safe half of the
     * choice: a phone still holding the previous household's record is a worse state than a
     * pairing that has to be tried again.
     */
    fun replaceErasingOld(
        file: File,
        content: String,
    ) {
        withLock(file) {
            val staged = stageLocked(file, content)
            try {
                if (!SecureErase.erase(file)) {
                    throw IOException("could not erase $file before replacing it")
                }
                moveIntoPlace(staged, file)
            } finally {
                if (staged.exists()) staged.delete()
            }
        }
    }

    /**
     * Writes [content] to a flushed sibling temporary file and hands it back.
     *
     * The temporary is created owner-only *before* any content is written (R9-AN-04): a
     * default-umask file is readable by the group and others for the moment it exists, and
     * `deleteOnExit` would leave the diary's next value in a world-readable name if the
     * process died between the write and the rename. `createNewFile` under a `0600`
     * FileAttribute is the one call that sets the mode atomically with creation.
     */
    private fun stageLocked(
        file: File,
        content: String,
    ): File {
        val parent = file.parentFile ?: throw IOException("file has no parent: $file")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("could not create parent directory: $parent")
        }

        val temporary = createOwnerOnly(parent, file.name)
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

    /** A fresh `.<name>.<random>.tmp` with mode 0600, created by the filesystem, not by a later chmod. */
    private fun createOwnerOnly(
        parent: File,
        name: String,
    ): File {
        val permissions =
            PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString(OWNER_ONLY),
            )
        return Files
            .createTempFile(
                parent.toPath(),
                ".$name.",
                ".tmp",
                permissions,
            ).toFile()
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
        } finally {
            // The rename is durable only when the directory entry is (R9-AN-04): a power
            // loss after the move but before the parent's own metadata reached the disk
            // leaves the old document in place, which is the failure this ordering exists
            // to prevent. A filesystem that cannot sync a directory still has the rename.
            runCatching {
                FileChannel.open(target.parentFile!!.toPath(), StandardOpenOption.READ).use {
                    it.force(true)
                }
            }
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

    /**
     * The cross-process half of [withLock]: an exclusive OS lock on `.<name>.lock`
     * beside [file], held for the duration of [action].
     *
     * Blocking rather than try-lock, because every holder is a short
     * read-modify-write; if the lock cannot be taken at all (an unwritable
     * directory, a filesystem without advisory locks) the caller runs anyway:
     * a store that refuses to work because its lock file failed would be worse
     * than the lost-update window it is closing, and the atomic rename still
     * guarantees a reader never sees a torn document.
     */
    private fun <T> lockAcrossProcesses(
        file: File,
        action: () -> T,
    ): T {
        val lockFile = File(file.parentFile, ".${file.name}.lock")
        val channel =
            runCatching {
                lockFile.parentFile?.mkdirs()
                FileChannel.open(
                    lockFile.toPath(),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                )
            }.getOrNull() ?: return action()
        try {
            // The lock is released by closing the channel in the finally block, so the
            // handle itself is not kept: one holder, one short critical section.
            runCatching { channel.lock() }
                // A second lock on the same file from this JVM is an exception, not a
                // wait. The ReentrantLock above already orders this process's threads,
                // so it can only happen for a *different* path spelling of one file.
                .onFailure { error ->
                    if (error !is OverlappingFileLockException) throw error
                }
            return action()
        } finally {
            runCatching { channel.close() }
        }
    }
}
