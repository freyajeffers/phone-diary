package com.jeffers.phonediary.security

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom

/**
 * The key the encrypted diary database is opened with, or why there is none.
 *
 * [Ready] carries the raw 32 bytes SQLCipher uses as its key. [CorruptedOrWiped] is the
 * fail-closed answer: the wrapped key is there but cannot be unwrapped, or the database
 * is there but the key is not. Neither case may mint a fresh key, because doing so would
 * leave the old ciphertext behind and open an empty database next to it — the app would
 * look like it had simply forgotten everything.
 */
sealed interface DatabaseKeyState {
    class Ready(
        val key: ByteArray,
    ) : DatabaseKeyState

    data object CorruptedOrWiped : DatabaseKeyState
}

/**
 * Creates and unwraps the database key.
 *
 * The database itself is encrypted with a 32-byte random key. That key never exists in
 * the clear on disk: [DeviceKeyVault] wraps it with a non-exportable Keystore key
 * (StrongBox where the phone has it, the TEE otherwise), so copying the file off the
 * phone yields ciphertext that cannot be unwrapped anywhere else.
 *
 * The file lives in `noBackupFilesDir`, which the system's cloud backup and
 * device-transfer never read: a wrapped key restored onto another phone is useless,
 * and a stale one restored over a fresh install would lock the new database out.
 *
 * `wrap` and `unwrap` are injectable so the fail-closed decisions can be tested on a
 * JVM, where Android Keystore does not exist. Production always uses the defaults.
 */
object DatabaseKeyVault {
    const val FILE_NAME = "pd_db_key.bin"

    private const val KEY_BYTES = 32
    private const val TAG = "PD_DB_KEY"

    /**
     * Returns the key to open the database with, creating and wrapping a new one only
     * when there is neither a key nor a database.
     *
     * @param databaseExists whether the encrypted database file is already on disk. Pass
     *   the real answer: a missing key beside an existing database is exactly the
     *   Keystore-wipe case that must not be "recovered" by starting over.
     */
    fun loadOrCreate(
        context: Context,
        databaseExists: Boolean,
        wrap: (ByteArray) -> String = { key -> DeviceKeyVault.seal(key, VaultDomains.DATABASE_KEY) },
        unwrap: (String) -> DeviceKeyVault.Opened = { value ->
            DeviceKeyVault.openTagged(value, VaultDomains.DATABASE_KEY)
        },
    ): DatabaseKeyState {
        val file = File(context.noBackupFilesDir, FILE_NAME)
        if (file.exists()) return unwrapExisting(file, unwrap, wrap)
        if (databaseExists) {
            Log.e(TAG, "the database exists but $FILE_NAME does not; refusing to open it with a new key")
            return DatabaseKeyState.CorruptedOrWiped
        }

        val key = ByteArray(KEY_BYTES).also { SecureRandom().nextBytes(it) }
        if (writeWrapped(file, key, wrap)) return DatabaseKeyState.Ready(key)

        key.fill(0)
        return DatabaseKeyState.CorruptedOrWiped
    }

    fun exists(context: Context): Boolean = File(context.noBackupFilesDir, FILE_NAME).exists()

    /** Deletes the wrapped key. Called only where the database is deleted too. */
    fun delete(context: Context) {
        val file = File(context.noBackupFilesDir, FILE_NAME)
        if (!file.delete() && file.exists()) Log.w(TAG, "could not delete $FILE_NAME")
    }

    private fun unwrapExisting(
        file: File,
        unwrap: (String) -> DeviceKeyVault.Opened,
        wrap: (ByteArray) -> String,
    ): DatabaseKeyState {
        val key =
            runCatching { unwrap(file.readText(Charsets.UTF_8).trim()) }
                .onFailure { Log.e(TAG, "could not unwrap $FILE_NAME", it) }
                .getOrNull()
        if (key == null || key.plaintext.size != KEY_BYTES) {
            key?.plaintext?.fill(0)
            return DatabaseKeyState.CorruptedOrWiped
        }
        if (key.legacy) {
            // Written before slots existed. Rewritten under this store's own label so the
            // database key cannot be transplanted into another slot from the next launch
            // onwards (R12-A2-04). A failure here is not fatal: the key opened.
            runCatching {
                if (writeWrapped(file, key.plaintext, wrap)) {
                    Log.i(TAG, "rewrote $FILE_NAME under its slot label")
                }
            }
        }
        return DatabaseKeyState.Ready(key.plaintext)
    }

    private fun writeWrapped(
        file: File,
        key: ByteArray,
        wrap: (ByteArray) -> String,
    ): Boolean =
        try {
            atomicWrite(file, wrap(key))
            true
        } catch (expected: Exception) {
            Log.e(TAG, "could not store the wrapped database key", expected)
            false
        }

    /**
     * A temporary file, flushed to disk, renamed over the target — the same shape as
     * [AtomicFileStore]'s writes, which this module cannot import: `:core-data` depends
     * on `:core-security`, never the other way round.
     */
    private fun atomicWrite(
        file: File,
        text: String,
    ) {
        val parent = file.parentFile ?: throw IOException("the key file has no parent: $file")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("could not create $parent")
        }

        val temporary = File.createTempFile(".${file.name}.", ".tmp", parent)
        try {
            FileOutputStream(temporary).use { output ->
                output.write(text.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            moveIntoPlace(temporary, file)
        } finally {
            if (temporary.exists()) temporary.delete()
        }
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
        } catch (expected: AtomicMoveNotSupportedException) {
            if (!temporary.renameTo(target)) throw IOException("could not replace $target", expected)
        }
    }
}
