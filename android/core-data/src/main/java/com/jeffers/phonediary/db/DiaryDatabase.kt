package com.jeffers.phonediary.db

import android.content.Context
import android.util.Log
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.security.DatabaseKeyState
import com.jeffers.phonediary.security.DatabaseKeyVault
import net.zetetic.database.sqlcipher.SQLiteConnection
import net.zetetic.database.sqlcipher.SQLiteDatabaseHook
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import java.io.File

/**
 * Opens — and hands out — the phone's encrypted store.
 *
 * The file is opened with SQLCipher under a key from [DatabaseKeyVault], so the diary,
 * the signed policy and the receipt are ciphertext on disk. Two behaviours matter more
 * than the encryption itself:
 *
 *  - **One connection per process.** SQLite and SQLCipher both serialise writers, and a
 *    second `RoomDatabase` over the same file would multiply the memory and the WAL, so
 *    the store is a singleton that is explicitly [close]d only when it is being [wipe]d.
 *  - **Fail closed.** If the wrapped key cannot be unwrapped, or an existing database
 *    cannot be opened with it, this throws [StorageUnavailableException] instead of
 *    creating a fresh key over the old ciphertext. A phone whose Keystore was wiped must
 *    look broken, not look empty.
 */
object DiaryDatabase {
    const val FILE_NAME = "diary.db"

    private const val TAG = "PD_DB"
    private const val CIPHER_LIBRARY = "sqlcipher"

    private val lock = Any()

    @Volatile private var cached: PhoneDiaryDatabase? = null

    @Volatile private var unavailable = false

    /**
     * The store, opened and migrated on first use.
     *
     * @throws StorageUnavailableException when the key cannot be unwrapped or the
     *   database cannot be opened. Callers that must not crash (receivers, collectors)
     *   catch it; the stores in `data` do.
     */
    fun get(context: Context): PhoneDiaryDatabase {
        cached?.let { if (it.isOpen) return it }
        synchronized(lock) {
            cached?.let { if (it.isOpen) return it }
            val appContext = context.applicationContext
            val file = appContext.getDatabasePath(FILE_NAME)
            if (file.exists() && file.length() == 0L) {
                file.delete()
            }
            val database = openEncrypted(appContext, file)
            LegacyMigration.migrate(appContext, database)
            cached = database
            unavailable = false
            return database
        }
    }

    /** The last outcome, for a screen or a log that wants to say why recording stopped. */
    fun state(): StorageState = if (unavailable) StorageState.CORRUPTED_OR_WIPED else StorageState.READY

    /**
     * Builds a database over [file] with an explicit helper factory.
     *
     * Production passes a SQLCipher factory; tests pass the framework one, because
     * SQLCipher's native library is an Android binary and the JVM gate has no phone
     * under it. Both paths use the same schema, DAOs, journal mode and transactions.
     */
    fun open(
        context: Context,
        name: String,
        factory: SupportSQLiteOpenHelper.Factory,
    ): PhoneDiaryDatabase {
        val database =
            Room
                .databaseBuilder(context.applicationContext, PhoneDiaryDatabase::class.java, name)
                .openHelperFactory(factory)
                .addMigrations(*MIGRATIONS.toTypedArray())
                .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
                // The JSON stores were synchronous, and every caller is a receiver, a
                // collector or a screen that reads the queue before drawing. Making the
                // facades suspend would change four features in this card; the queries are
                // single-row and the file is local, so they stay synchronous — but this is
                // the compromise, not a recommendation.
                .allowMainThreadQueries()
                .build()

        // Force the open now: Room opens lazily on the first query, and a wrong key must
        // fail here rather than halfway through a capture.
        database.openHelper.writableDatabase
        return database
    }

    /**
     * Every schema change this build can make in place, oldest first.
     *
     * A migration rather than `fallbackToDestructiveMigration`, because the encrypted store
     * holds the queue, the policy in force and the child's receipt: a destructive fallback
     * would "fix" a schema mismatch by deleting a child's diary.
     */
    val MIGRATIONS: List<Migration> = listOf(AddDeadLetters, AddAuditColumns)

    /**
     * Version 3: the columns the Diary page's audit reads.
     *
     * `events` gains the content digest and the chain link, `dead_letters` the payload digest,
     * `captures` the receipt digest, and `policy` keeps the envelope and signature it was
     * accepted with. Every one is nullable or defaulted, so an existing row migrates as
     * "not recorded" and the audit says so instead of calling it broken.
     */
    internal object AddAuditColumns : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `events` ADD COLUMN `payload_sha256` TEXT")
            db.execSQL("ALTER TABLE `events` ADD COLUMN `chain_hash` TEXT")
            db.execSQL("ALTER TABLE `dead_letters` ADD COLUMN `payload_sha256` TEXT")
            db.execSQL("ALTER TABLE `captures` ADD COLUMN `digest` TEXT")
            db.execSQL("ALTER TABLE `policy` ADD COLUMN `signed_payload` TEXT")
            db.execSQL("ALTER TABLE `policy` ADD COLUMN `signature` TEXT")
            db.execSQL(
                "ALTER TABLE `policy` ADD COLUMN `envelope_version` INTEGER NOT NULL DEFAULT 0",
            )
        }
    }

    /** Version 2: the shelf of events the server refused (R12-A1-05). */
    internal object AddDeadLetters : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `dead_letters` (" +
                    "`seq` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`event_id` TEXT NOT NULL, " +
                    "`event_type` TEXT NOT NULL, " +
                    "`observed_at` TEXT NOT NULL, " +
                    "`local_seq` INTEGER, " +
                    "`quarantined_at` INTEGER NOT NULL, " +
                    "`security` INTEGER NOT NULL, " +
                    "`payload` TEXT NOT NULL)",
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_dead_letters_event_id` ON `dead_letters` (`event_id`)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_dead_letters_quarantined_at` ON `dead_letters` (`quarantined_at`)",
            )
        }
    }

    fun close() {
        synchronized(lock) {
            runCatching { cached?.close() }
            cached = null
            PolicyStore.invalidateCache()
        }
    }

    /**
     * Opens [name] under [key] with the real SQLCipher factory.
     *
     * This is the seam the device test uses: it exercises the same library load, hook and
     * page encryption as [get] without touching the phone's own diary or key file. Nothing
     * in the app calls it — production always goes through [get], which owns the key.
     */
    fun openWithKey(
        context: Context,
        name: String,
        key: ByteArray,
    ): PhoneDiaryDatabase = open(context, name, cipherFactory(key))

    /**
     * Deletes the database and its key. Used by a parent's reset and by a restore, which
     * must not leave the previous diary's queue behind.
     */
    fun wipe(context: Context) {
        val appContext = context.applicationContext
        close()
        val base = appContext.getDatabasePath(FILE_NAME)
        listOf(base, File("${base.path}-wal"), File("${base.path}-shm"), File("${base.path}-journal"))
            .forEach { file ->
                if (!file.delete() && file.exists()) Log.w(TAG, "could not delete ${file.name}")
            }
        DatabaseKeyVault.delete(appContext)
        PolicyStore.invalidateCache()
        unavailable = false
    }

    private fun openEncrypted(
        context: Context,
        file: File,
    ): PhoneDiaryDatabase {
        val state = DatabaseKeyVault.loadOrCreate(context, databaseExists = file.exists())
        val key =
            when (state) {
                is DatabaseKeyState.Ready -> state.key
                DatabaseKeyState.CorruptedOrWiped -> {
                    unavailable = true
                    throw StorageUnavailableException(
                        "the wrapped database key is unusable; refusing to start a new database",
                    )
                }
            }

        return try {
            open(context, FILE_NAME, cipherFactory(key))
        } catch (expected: Exception) {
            unavailable = true
            throw StorageUnavailableException("the encrypted database could not be opened", expected)
        } catch (expected: UnsatisfiedLinkError) {
            unavailable = true
            throw StorageUnavailableException("SQLCipher's native library is missing", expected)
        } finally {
            // SupportOpenHelperFactory has copied the passphrase while opening. Do not leave the
            // raw DEK in the caller's heap after the connection has been created.
            key.fill(0)
        }
    }

    private fun cipherFactory(key: ByteArray): SupportSQLiteOpenHelper.Factory {
        // The AAR ships libsqlcipher.so for every ABI the app targets but does not load it
        // itself; the explicit load is idempotent and turns a packaging mistake into a
        // clear failure instead of a delayed UnsatisfiedLinkError on the first query.
        System.loadLibrary(CIPHER_LIBRARY)
        return SupportOpenHelperFactory(key, CipherMemorySecurity, true)
    }

    /**
     * `cipher_memory_security = ON` zeroes SQLCipher's own heap copies of pages and keys.
     * `secure_delete = ON` overwrites deleted rows and freed pages instead of leaving them in
     * the file, so a `DELETE` is a wipe rather than a pointer move (R10-ADV2-03).
     *
     * Both run in `postKey`, before the first page is read, and only on the SQLCipher path.
     * The raw key itself is zeroed by the factory's `clearPassphrase` flag.
     */
    private object CipherMemorySecurity : SQLiteDatabaseHook {
        override fun preKey(connection: SQLiteConnection) = Unit

        override fun postKey(connection: SQLiteConnection) {
            connection.execute("PRAGMA cipher_memory_security = ON", emptyArray(), null)
            connection.executeForLong("PRAGMA secure_delete = ON", emptyArray(), null)
            // temp_store returns no row when set, so executeForLong would throw; the
            // library already ships with TEMP_STORE=2, and this keeps it explicit.
            connection.execute("PRAGMA temp_store = MEMORY", emptyArray(), null)
            // No WAL checkpoint here: postKey runs before the first page is read, the
            // connection has no WAL yet, and `PRAGMA wal_checkpoint` answers with a
            // result row, which executeForLong rejects by throwing and would abort
            // every open. A reset deletes the WAL sidecar with the database (see wipe).
        }
    }
}
