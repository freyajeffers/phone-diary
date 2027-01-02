package com.jeffers.phonediary.backup

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Base64
import android.util.Log
import com.jeffers.phonediary.data.CustodyLatch
import com.jeffers.phonediary.data.DeviceStore
import com.jeffers.phonediary.data.Enrollment
import com.jeffers.phonediary.data.PersonFacing
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.db.DiaryDatabase
import com.jeffers.phonediary.db.LegacyMigration
import com.jeffers.phonediary.push.PushEndpointCleanup
import com.jeffers.phonediary.security.DatabaseKeyVault
import com.jeffers.phonediary.security.DeviceKeyVault
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant

/**
 * Moving a phone's settings between builds.
 *
 * The problem this solves: a debug build and a release build of this app have the
 * same `applicationId` but different signing keys, so Android refuses to install one
 * over the other. The only supported path across is uninstall → install, and an
 * uninstall deletes everything, including the Keystore entry that wraps the device's
 * private key. Without this, switching builds turns the phone into a new device with
 * no history, and the portal would show a stranger.
 *
 * The backup is the preference set and the small files the app owns — settings, the
 * receipt, the inventory cache — and nothing else: no key material, no event rows. It
 * is encrypted with the key Supabase holds for this device, and its hash is
 * registered with the server when it is written. On import the server checks that hash
 * against this device's own record before anything is written — so a doctored file, a
 * file from another phone, or an old copy someone edited is refused, not restored.
 *
 * Restoring brings the settings back and then leaves the phone unpaired: the identity
 * key never left the exporting phone, so the restored phone pairs again. That is why
 * the export clears this phone and why the restore copy says "settings", not "diary".
 */
class BackupService(
    private val context: Context,
) {
    private val json =
        Json {
            prettyPrint = true
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    data class Result(
        val deviceRestored: Boolean,
        val prefFiles: Int,
        val prefEntries: Int,
        val extras: Int,
        /** Entries a restore refused: a path outside the sandbox, or a file this build never writes. */
        val refused: Int = 0,
    )

    /**
     * The key the server released does not open this file, or what it opens is not a
     * payload this build can read.
     *
     * Deliberately distinct from [BackupCrypto.NotBackup]: by the time this can be
     * thrown the one-time code has been spent, so the message must not suggest that
     * retrying with the same code is possible.
     */
    class Unreadable(
        cause: Throwable,
    ) : Exception("The key the server holds for this phone does not open that file.", cause),
        PersonFacing

    /**
     * Writes the backup, registers it with the server, then **clears this phone**.
     *
     * Registration is what makes the file verifiable later: without it, "restore a
     * backup" would mean "restore whatever file is presented".
     *
     * The destination is opened only once the container is complete (see [BackupScratch]):
     * the chosen document is truncated by opening it for writing, so a failure while
     * sealing has to happen before that, not after.
     *
     * The clearing is not optional. An export exists to move a device between builds,
     * and a phone that keeps recording after its diary was copied becomes a second,
     * divergent device the moment the copy is restored — same identity, different
     * history. The UI says so before it runs, and asks for confirmation.
     *
     * @return what was written, so the caller can say so plainly.
     */
    fun export(
        uri: Uri,
        api: PhoneDiaryApi,
        /** True only when a 2-of-2 co-signature for this export has been verified (W12-02C). */
        authorized: Boolean = false,
    ): Result {
        // R9-SM-05. A latched family's guarantee is that no single party can move the child's
        // diary or its identity. An export both copies everything and then erases the phone, so
        // it is the one operation that has to be gated on the family's own authority rather
        // than on the phone's owner. No path passes `authorized` today: the co-signing flow
        // arrives with `W12-02C`, so a latched family is refused rather than half-gated.
        ExportGate.refusal(CustodyLatch.latched(), authorized)?.let { reason ->
            throw CustodyRefused(reason)
        }

        val store = DeviceStore(context)
        val enrollment = store.load() ?: error("this phone is not paired yet")
        api.restoreSession(enrollment.toSession())
        api.persistSessionTo(store)

        // R12-A2-06. The backup key and the plaintext it opens are the two things in this class
        // that must not be left lying in the heap for the rest of the process's life: the key is
        // what the server holds for this phone, and the plaintext is the whole diary's settings.
        // Both are zeroed on every exit, including the failures — that is what `finally` is for.
        val key = fetchBackupKey(api)
        try {
            return exportWithKey(api, uri, key, enrollment)
        } finally {
            key.fill(0)
        }
    }

    private fun exportWithKey(
        api: PhoneDiaryApi,
        uri: Uri,
        key: ByteArray,
        enrollment: Enrollment,
    ): Result {
        val scratchDir = BackupScratch.directory(context.cacheDir)
        val startedAt = System.currentTimeMillis()
        // One that is still here is debris from a write that was killed before its
        // `finally` could run; it is not anybody's backup and nothing can read it.
        val swept = BackupScratch.sweep(scratchDir, startedAt)
        if (swept > 0) Log.i(TAG, "discarded $swept orphaned scratch files")

        val result =
            BackupScratch.withFile(scratchDir, "export", startedAt) { scratch ->
                val sealed = seal(key)
                scratch.writeBytes(sealed.bytes)
                val out =
                    context.contentResolver.openOutputStream(uri, "wt")
                        ?: error("could not open $uri for writing")
                out.use { target -> scratch.inputStream().use { it.copyTo(target) } }
                register(api, sealed.bytes)
                summary(sealed)
            }

        check(PushEndpointCleanup.prepareForIdentityClear(context, enrollment)) {
            "could not schedule push endpoint cleanup"
        }
        val cleared = clearLocalState()
        // The identity goes too: a phone that has been exported is either about to be
        // uninstalled or is being handed on, and either way a leftover pairing would
        // keep syncing as the device the backup now represents.
        runCatching { DeviceStore(context).clear() }
        Log.i(TAG, "cleared after export: $cleared preference files, identity removed")

        return result
    }

    /** Stream-based core, so the round trip is testable without a document picker. */
    fun exportTo(
        out: OutputStream,
        key: ByteArray,
        api: PhoneDiaryApi? = null,
    ): Result {
        val sealed = seal(key)
        out.write(sealed.bytes)
        out.flush()

        api?.let { register(it, sealed.bytes) }

        Log.i(
            TAG,
            "exported schema=${sealed.payload.schema} prefs=${sealed.payload.prefs.size} " +
                "bytes=${sealed.bytes.size}",
        )
        return summary(sealed)
    }

    /**
     * The container, before anything has been written anywhere.
     *
     * Separate from [exportTo] because sealing is the step that can refuse — no identity
     * to carry, a key that does not fit the algorithm, a payload that will not encode —
     * and every one of those must happen while the destination is still untouched.
     *
     * The encoded payload is the whole of this phone's settings in the clear, so it is zeroed as
     * soon as the container exists (R12-A2-06).
     */
    private class Sealed(
        val payload: BackupPayload,
        val bytes: ByteArray,
    )

    private fun seal(key: ByteArray): Sealed {
        val payload = buildPayload()
        val plain = json.encodeToString(BackupPayload.serializer(), payload).toByteArray()
        return try {
            Sealed(payload, BackupCrypto.sealWithKey(plain, key))
        } finally {
            plain.fill(0)
        }
    }

    /** Names the file to the server, which is what makes it verifiable on restore. */
    private fun register(
        api: PhoneDiaryApi,
        sealed: ByteArray,
    ) {
        api.rpc(
            "rpc_register_backup_v1",
            buildJsonObject {
                put("p_sha256", sha256Hex(sealed))
                put("p_size", sealed.size)
            },
        )
    }

    private fun summary(sealed: Sealed): Result =
        Result(
            deviceRestored = sealed.payload.device != null,
            prefFiles = sealed.payload.prefs.size,
            prefEntries =
                sealed.payload.prefs.values
                    .sumOf { it.size },
            extras = sealed.payload.extras.size,
        )

    /**
     * Restores over whatever this install has. Preferences are cleared first: a merge
     * would leave this build's defaults mixed with the other build's state, which is
     * exactly the half-migrated device that is worse than a new one.
     *
     * @param clearExisting replace what is on this phone. The default, because the
     *        usual reason to restore is that this install has nothing worth keeping,
     *        and a merge of two devices' state is a device that is neither.
     */
    fun import(
        uri: Uri,
        authorization: RestoreGate.Authorization,
        clearExisting: Boolean = true,
    ): Result {
        val input =
            context.contentResolver.openInputStream(uri)
                ?: error("could not open $uri for reading")
        return input.use { importFrom(it, authorization, clearExisting) }
    }

    /**
     * Reads the file, proves it is a payload this build can apply, and only then
     * writes anything.
     *
     * Blocking: file, crypto and `SharedPreferences.commit` work, so it belongs on a
     * background dispatcher ([com.jeffers.phonediary.backup.restoreBackup] is the
     * restore entry point that guarantees that).
     */
    fun importFrom(
        input: InputStream,
        authorization: RestoreGate.Authorization,
        clearExisting: Boolean = true,
    ): Result {
        // The cap is enforced while reading, not after: `readBytes()` grows an array to
        // whatever the stream turns out to hold, so the size check in `verify` would run
        // only once the oversized file was already in memory (R12-A2-03).
        val bytes = BoundedRead.read(input, RestoreFlow.MAX_BACKUP_BYTES)
        return apply(verify(bytes, authorization), clearExisting)
    }

    /**
     * A payload that has been opened and checked, but not yet written anywhere.
     *
     * Constructible only here, so `apply` cannot receive a payload nobody decrypted.
     */
    class Verified internal constructor(
        val prefFiles: Int,
        val prefEntries: Int,
        val extras: Int,
        internal val payload: BackupPayload,
    )

    /**
     * The first half of a restore: everything that can fail before this phone's state
     * is touched.
     *
     * Nothing is cleared, nothing is written. A file that does not decrypt with the key
     * the server released, was written by a newer schema, belongs to another package,
     * or names another device is refused here — which is what makes the order in
     * [RestoreFlow] worth having: the code is already spent by this point, but the
     * diary on this phone is not.
     */
    fun verify(
        bytes: ByteArray,
        authorization: RestoreGate.Authorization,
    ): Verified {
        // Restore is an onboarding step. A phone that is already paired has live state
        // — a queue, a ledger, a running guard — and overwriting it mid-life is how a
        // device ends up half one thing and half another.
        require(
            DeviceStore(context).load() == null &&
                !File(context.noBackupFilesDir, "device.json").exists(),
        ) {
            "This phone is already set up or its enrollment cannot be read. Restore is only available before pairing."
        }
        require(bytes.size <= RestoreFlow.MAX_BACKUP_BYTES) {
            "that backup is larger than a phone backup can be (${bytes.size} bytes)"
        }
        // R12-A2-03. The server compares the file's digest with the one it registered, and used
        // to hand the key back with `backup_verified = false` when it did not recognise the
        // file. Nothing read that flag, so the check existed and was never applied: a file this
        // device did not write was one decrypt away from being applied. It is refused here,
        // before the key is used, so the sentence names the real problem rather than a tag
        // failure a person cannot act on.
        require(authorization.backupVerified) {
            "the server does not recognise this file as one this phone wrote, so nothing was " +
                "restored"
        }

        // Provenance is already settled: the server refused a file this device did not
        // write, and the key only opens a file sealed for this device.
        //
        // The opened bytes are this phone's settings in the clear, so they are zeroed as soon as
        // they have been parsed rather than left for the collector (R12-A2-06).
        val plain =
            try {
                BackupCrypto.openWithKey(bytes, authorization.backupKey)
            } catch (e: BackupCrypto.WrongPassphrase) {
                throw Unreadable(e)
            }

        val payload =
            try {
                val text = plain.decodeToString()
                json.decodeFromString(BackupPayload.serializer(), text)
            } catch (e: SerializationException) {
                throw Unreadable(e)
            } finally {
                plain.fill(0)
            }

        require(payload.schema <= BackupPayload.SCHEMA) {
            "this backup was written by a newer version (schema ${payload.schema})"
        }
        require(payload.packageName == context.packageName) {
            "that backup belongs to ${payload.packageName}, not ${context.packageName}"
        }

        val backupDevice = requireNotNull(payload.device) { "that backup has no device identity in it" }
        val backupDeviceId = backupDevice.deviceId
        require(backupDeviceId == authorization.deviceId) {
            "that backup belongs to a different phone; the code was issued for this one"
        }

        require(backupDevice.familyId == authorization.familyId) {
            "that backup belongs to a different household; the code was issued for another one"
        }

        // R12-A2-03. A payload is a shared-preferences tree and a directory listing, so a file
        // that decodes is not necessarily a file a phone can apply: one entry per preference, a
        // few thousand preferences and a few hundred small files is already far more than this
        // app writes. Counting first means a payload-shaped zip bomb is refused by arithmetic
        // rather than by running out of memory halfway through `apply`.
        val entries = payload.prefs.values.sumOf { it.size }
        require(payload.prefs.size <= RestoreFlow.MAX_PREF_FILES) {
            "that backup carries ${payload.prefs.size} preference files, which is more than " +
                "this app writes (${RestoreFlow.MAX_PREF_FILES})"
        }
        require(entries <= RestoreFlow.MAX_PREF_ENTRIES) {
            "that backup carries $entries preferences, which is more than this app writes " +
                "(${RestoreFlow.MAX_PREF_ENTRIES})"
        }
        require(payload.extras.size <= RestoreFlow.MAX_EXTRAS) {
            "that backup carries ${payload.extras.size} files, which is more than this app " +
                "writes (${RestoreFlow.MAX_EXTRAS})"
        }

        return Verified(
            prefFiles = payload.prefs.size,
            prefEntries = entries,
            extras = payload.extras.size,
            payload = payload,
        )
    }

    /**
     * The second half: the only step that destroys local state, and it runs after
     * [verify] has already agreed the file is this device's.
     *
     * Provenance is settled by then; the *paths inside* are not, so every entry goes through
     * [BackupConfinement] before anything is written. An entry that is refused is counted
     * rather than obeyed or silently dropped: the person restoring sees the number, which is
     * the difference between "your settings came back" and "most of them did".
     */
    fun apply(
        verified: Verified,
        clearExisting: Boolean = true,
    ): Result {
        val payload = verified.payload

        // Validate every value and destination before destructive clearing. Otherwise a malformed
        // extra (or an invalid path discovered only during application) can erase the existing
        // install and fail halfway through the restore with no recoverable transaction.
        payload.prefs.forEach { (_, values) ->
            values.forEach { (_, pref) ->
                require(BackupPref.decode(pref) != null) { "that backup contains an unreadable preference" }
            }
        }
        payload.extras.forEach { (_, base64) ->
            require(runCatching { Base64.decode(base64, Base64.NO_WRAP) }.isSuccess) {
                "that backup contains an invalid extra file"
            }
        }

        // Validate destination confinement before any destructive operation. Entries in the
        // reviewed exclusion list remain counted as refused during apply; malformed paths are
        // rejected now so they cannot erase local state and fail later.
        val prefDir = File(context.applicationInfo.dataDir, "shared_prefs")
        payload.prefs.keys.forEach { name ->
            require(BackupConfinement.prefsName(prefDir, name) != null) {
                "that backup contains an unsafe preference file name"
            }
        }
        payload.extras.keys.forEach { name ->
            require(
                BackupConfinement.extraTarget(context.noBackupFilesDir, name, ::isExcludedFromBackup) != null ||
                    isExcludedFromBackup(name),
            ) { "that backup contains an unsafe extra file name" }
        }

        // Clear only after all payload validation has succeeded.
        val cleared = if (clearExisting) clearLocalState() else 0

        val prefRestore = restorePreferences(payload, prefDir, clearExisting)
        val extraRestore = restoreExtras(payload, clearExisting)
        val entries = prefRestore.entries
        val extras = extraRestore.extras

        val deviceRestored = payload.device?.let { restoreDevice(it) } ?: false
        val refused = prefRestore.refusedPrefs + extraRestore.refusedExtras + prefRestore.refusedValues

        Log.i(
            TAG,
            "imported prefs=$entries extras=$extras device=$deviceRestored cleared=$cleared refused=$refused",
        )
        return Result(
            deviceRestored = deviceRestored,
            prefFiles = verified.prefFiles,
            prefEntries = entries,
            extras = extras,
            refused = refused,
        )
    }

    private data class PrefRestore(
        val entries: Int,
        val refusedPrefs: Int,
        val refusedValues: Int,
    )

    private data class ExtraRestore(
        val extras: Int,
        val refusedExtras: Int,
    )

    private fun restorePreferences(
        payload: BackupPayload,
        prefDir: File,
        clearExisting: Boolean,
    ): PrefRestore {
        var entries = 0
        var refusedPrefs = 0
        var refusedValues = 0
        payload.prefs.forEach { (name, values) ->
            val safe = BackupConfinement.prefsName(prefDir, name)
            if (safe == null) {
                refusedPrefs += 1
                return@forEach
            }
            val prefs = context.getSharedPreferences(safe, Context.MODE_PRIVATE)
            // A merge (clearExisting = false) keeps every value already on this phone and
            // only fills in keys the backup adds. Replacing is the opt-out that clears first.
            val editor = if (clearExisting) prefs.edit().clear() else prefs.edit()
            values.forEach { (key, pref) ->
                // R9-SM-05. Four names are the phone's own custody state, not settings: a
                // restored `split_custody_latched` would un-latch (or latch) a family from a
                // file, and a restored `boot_counter` or `last_sync_seq` would make a replayed
                // command look fresh. They are refused and counted like any other entry.
                if (key.lowercase() in neverRestoredKeys) {
                    refusedValues += 1
                    return@forEach
                }
                if (!clearExisting && prefs.contains(key)) return@forEach
                val value = BackupPref.decode(pref) ?: return@forEach
                when (value) {
                    is Boolean -> editor.putBoolean(key, value)
                    is Int -> editor.putInt(key, value)
                    is Long -> editor.putLong(key, value)
                    is Float -> editor.putFloat(key, value)
                    is String -> editor.putString(key, value)
                    is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
                }
                entries += 1
            }
            // commit, not apply: the caller is about to leave the app, and a queued
            // write that dies with the process is a lost migration.
            check(editor.commit()) { "could not write preferences $safe" }
        }
        return PrefRestore(entries, refusedPrefs, refusedValues)
    }

    private fun restoreExtras(
        payload: BackupPayload,
        clearExisting: Boolean,
    ): ExtraRestore {
        var extras = 0
        var refusedExtras = 0
        payload.extras.forEach { (name, base64) ->
            val target = BackupConfinement.extraTarget(context.noBackupFilesDir, name, ::isExcludedFromBackup)
            if (target == null) {
                refusedExtras += 1
                return@forEach
            }
            // A merge never overwrites a file this phone already has. It still counts the
            // backup entry as handled, so the result describes the backup rather than only
            // the bytes this run happened to write.
            if (!clearExisting && target.exists()) {
                extras += 1
                return@forEach
            }
            target.parentFile?.mkdirs()
            target.writeBytes(Base64.decode(base64, Base64.NO_WRAP))
            extras += 1
        }
        return ExtraRestore(extras, refusedExtras)
    }

    /**
     * Erases this install's state. Used by a parent's `reset_device` command and by a
     * restore that replaces rather than merges.
     *
     * Public because "put this phone back to setup" is a parent action, not an
     * implementation detail of the import.
     */
    fun wipeLocalState(): Int = clearLocalState()

    /**
     * Wipes this install's own state before a restore writes over it.
     *
     * Cleared through the preferences API rather than by deleting the XML, so the
     * in-memory copies go too — a file deleted behind a live process is rewritten on
     * the next edit, and the restore silently undoes itself.
     *
     * @return how many preference files were cleared.
     */
    private fun clearLocalState(): Int {
        val enrollment = DeviceStore(context).load()
        if (enrollment != null) {
            check(PushEndpointCleanup.prepareForIdentityClear(context, enrollment)) {
                "could not schedule push endpoint cleanup"
            }
        }
        if (enrollment == null) PushEndpointCleanup.clearLocalEndpoint(context)
        val prefDir = File(context.applicationInfo.dataDir, "shared_prefs")
        val names =
            prefDir
                .listFiles { file -> file.name.endsWith(".xml") }
                ?.map { it.name.removeSuffix(".xml") }
                .orEmpty()

        names.forEach { name ->
            context
                .getSharedPreferences(name, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
                .also { committed ->
                    check(committed) { "could not clear preferences $name" }
                }
        }
        check(names.all { name -> context.getSharedPreferences(name, Context.MODE_PRIVATE).all.isEmpty() }) {
            "preferences remained after local wipe"
        }

        // Databases and files this build wrote, but the backup did not carry: an old
        // queue or cache surviving a "restore" would contradict the restored state.
        //
        // The encrypted store is closed and deleted explicitly, before the directories are
        // swept: Room holds an open connection (and a WAL), and deleting a file underneath
        // it leaves the connection writing to an unlinked inode. The key goes with it — a
        // database whose key is gone is exactly the state the store refuses to open.
        DiaryDatabase.wipe(context)
        listOf("databases", "files").forEach { dirName ->
            File(context.applicationInfo.dataDir, dirName).listFiles()?.forEach { file ->
                check(file.deleteRecursively() || !file.exists()) {
                    "could not delete local $dirName entry ${file.name}"
                }
            }
        }

        // Everything else this install owns, not just the two directories a diary lives in.
        //
        // `noBackupFilesDir` holds the wrapped database key, the wrapped device key and the
        // pairing itself; `cacheDir` and `codeCacheDir` hold copies of whatever was last
        // rendered. The wipe used to stop at `files/`, so a "reset this phone" left the device
        // identity, the Keystore-wrapped keys and a cache of screen text on the disk — on the
        // one path whose whole job is leaving nothing behind (R10-ADV2-02).
        listOf(context.noBackupFilesDir, context.cacheDir, context.codeCacheDir).forEach { dir ->
            dir.listFiles()?.forEach { file ->
                check(file.deleteRecursively() || !file.exists()) {
                    "could not delete local ${dir.name} entry ${file.name}"
                }
            }
        }
        // And the Keystore key itself. Any ciphertext that survived the sweep is unreadable
        // without it, which is the difference between deleting files and destroying access.
        // A failure here is the one thing this path cannot call done: the files are gone but
        // the key that opens any surviving copy is not.
        check(DeviceKeyVault.destroy()) { "could not destroy the device wrapping key" }

        return names.size
    }

    /**
     * The payload, with no key material in it (R3-01).
     *
     * The container is sealed with a key Supabase holds, so the private half of this phone's
     * identity would be a thing the server could read — and that key is what proves an upload
     * came from this child. It stays in the hardware binding; the phone re-establishes its
     * identity by pairing, which is the step an export was already the preparation for.
     */
    private fun buildPayload(): BackupPayload {
        val enrollment = DeviceStore(context).load()

        val device = enrollment?.let { backupDevice(it) }

        return BackupPayload(
            packageName = context.packageName,
            versionName = appVersion(),
            createdAt = Instant.now().toString(),
            device = device,
            prefs = collectPrefs(),
            extras = collectExtras(),
        )
    }

    /** Fetches (or lets the server create) this device's backup key. */
    private fun fetchBackupKey(api: PhoneDiaryApi): ByteArray {
        val response = api.rpc("rpc_backup_key_v1")
        val encoded =
            response["key"]?.jsonPrimitive?.contentOrNull
                ?: error("the server returned no backup key")
        return Base64.decode(encoded, Base64.NO_WRAP)
    }

    private fun collectPrefs(): Map<String, Map<String, BackupPref>> {
        val dir = File(context.applicationInfo.dataDir, "shared_prefs")
        val names =
            dir
                .listFiles { file -> file.name.endsWith(".xml") }
                ?.map { it.name.removeSuffix(".xml") }
                .orEmpty()

        return names
            .mapNotNull { name ->
                val safe = BackupConfinement.prefsName(dir, name) ?: return@mapNotNull null
                safe to context.getSharedPreferences(safe, Context.MODE_PRIVATE)
            }.associate { (name, prefs) ->
                name to prefs.all.mapNotNull { (key, value) -> BackupPref.of(value)?.let { key to it } }.toMap()
            }.filterValues { it.isNotEmpty() }
    }

    private fun collectExtras(): Map<String, String> {
        return context.noBackupFilesDir
            .walkTopDown()
            .filter { it.isFile }
            .mapNotNull { file ->
                val path = file.relativeTo(context.noBackupFilesDir).path
                val safe =
                    BackupConfinement.extraTarget(context.noBackupFilesDir, path, ::isExcludedFromBackup)
                        ?: return@mapNotNull null
                if (!isPortableExtra(path) || safe.length() > MAX_EXTRA_BYTES) return@mapNotNull null
                path to Base64.encodeToString(safe.readBytes(), Base64.NO_WRAP)
            }.toMap()
    }

    /** Only files with an explicitly reviewed portable contract may leave noBackupFilesDir. */
    private fun isPortableExtra(path: String): Boolean = path in portableExtras || path.startsWith("cursors/")

    /**
     * The export's exclusion rule, applied on the way in as well as out.
     *
     * The list itself is [excludedFromBackup]; this is the question
     * [BackupConfinement.extraTarget] asks about each payload entry.
     */
    private fun isExcludedFromBackup(name: String): Boolean = name in excludedFromBackup

    /**
     * Never true any more: a backup carries the identity's public half only (R3-01).
     *
     * Writing the pairing without its key would be worse than not writing it — the phone would
     * claim an identity it cannot sign with, and every upload would be refused as a device
     * proof mismatch. So the settings are restored and the pairing is left to onboarding, which
     * is where a fresh key is generated and attested.
     */
    private fun restoreDevice(device: BackupDevice): Boolean {
        Log.i(
            TAG,
            "settings restored for ${device.deviceId}; the identity key stays on the exporting " +
                "phone, so this one pairs again",
        )
        return false
    }

    private fun appVersion(): String =
        runCatching {
            context.packageManager
                .getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
                .versionName
                .orEmpty()
        }.getOrDefault("unknown")

    companion object {
        private const val TAG = "PD_BACKUP"
        private const val DEVICE_FILE = "device.json"

        /**
         * The crash-recovery copy [DeviceStore] keeps beside the live enrollment.
         *
         * It is excluded on purpose, and not only because it is a second copy of a file
         * that must not travel: a restore that carried it could put a previous family's
         * enrollment back on the phone, where [DeviceStore] prefers it only when `device.json`
         * is unreadable — exactly the "stale enrollment" a restore must not create. The
         * recovery path stays on the device; it just does not travel.
         */
        private const val DEVICE_FILE_BACKUP = "device.json.bak"

        /**
         * The third enrollment copy [DeviceStore] keeps.
         *
         * Excluded for the same reason as [DEVICE_FILE_BACKUP]: it is a previous
         * enrollment, and a restore that carried it could put another family's
         * identity back on the phone.
         */
        private const val DEVICE_FILE_RECOVERY = "device.json.recovery"
        private const val MAX_EXTRA_BYTES = 1_000_000L

        /**
         * The names a restore never writes, in either shape (R9-SM-05).
         *
         * These are the phone's custody state, not the family's settings. `split_custody_latched`
         * is the one-way flag that decides whether v1 policies and unsupervised exports are
         * acceptable at all, `pinned_parent_keys` is the set of keys that may co-sign, and
         * `boot_counter` plus `last_sync_seq` are the replay floors. A file that could set any
         * of them would be a file that could un-latch a family, install a key of its own, or
         * rewind a replay window — so they are refused as a value *and* as a file name.
         */
        val neverRestoredKeys: Set<String> =
            setOf(
                "split_custody_latched",
                "pinned_parent_keys",
                "boot_counter",
                "last_sync_seq",
            )

        /**
         * What must not travel inside the app's own backup, applied on the way in as well
         * as out (see [BackupConfinement]): a payload that names one of these is a payload
         * this build did not write.
         */
        val excludedFromBackup: Set<String> =
            setOf(
                DEVICE_FILE,
                DEVICE_FILE_BACKUP,
                DEVICE_FILE_RECOVERY,
                DatabaseKeyVault.FILE_NAME,
                LegacyMigration.EVENTS_FILE,
                LegacyMigration.POLICY_FILE,
                LegacyMigration.CAPTURES_FILE,
            ) + neverRestoredKeys

        /** Explicitly portable files; unknown no-backup files never enter an export. */
        val portableExtras: Set<String> = setOf("push-endpoint.json")

        /** The same hash the server stores, so both sides name the file identically. */
        fun sha256Hex(bytes: ByteArray): String =
            java.security.MessageDigest
                .getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it) }
    }
}

/**
 * The device block a new backup carries: the public identity and no session material.
 *
 * The backup container is sealed with a key Supabase holds, so a token in it would be a live
 * credential the server can read and the family can keep. The session is re-issued by the
 * server when the restored phone pairs, and restore never writes an enrollment anyway. Schema
 * 2 files may still carry tokens; this function is what keeps new files from writing them, and
 * nothing reads a token out of a payload.
 */
internal fun backupDevice(stored: Enrollment): BackupDevice =
    BackupDevice(
        deviceId = stored.deviceId,
        familyId = stored.familyId,
        keyFingerprint = stored.keyFingerprint,
        publicKeyPem = stored.publicKeyPem,
        accessToken = null,
        refreshToken = null,
        expiresAtEpochSeconds = stored.expiresAtEpochSeconds,
        lastSyncAtEpochMillis = stored.lastSyncAtEpochMillis,
    )
