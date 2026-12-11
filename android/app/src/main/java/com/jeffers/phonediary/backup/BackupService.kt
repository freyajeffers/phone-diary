package com.jeffers.phonediary.backup

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.util.Log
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
 * Moving a device's identity and history between builds.
 *
 * The problem this solves: a debug build and a release build of this app have the
 * same `applicationId` but different signing keys, so Android refuses to install one
 * over the other. The only supported path across is uninstall → install, and an
 * uninstall deletes everything, including the Keystore entry that wraps the device's
 * private key. Without this, switching builds turns the phone into a new device with
 * no history, and the portal would show a stranger.
 *
 * The backup is encrypted with the key Supabase holds for this device, and its hash is
 * registered with the server when it is written. On import the server checks that hash
 * against this device's own record before anything is written — so a doctored file, a
 * file from another phone, or an old copy someone edited is refused, not restored.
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
    ): Result {
        val enrollment = DeviceStore(context).load() ?: error("this phone is not paired yet")
        api.restoreSession(enrollment.toSession())

        val key = fetchBackupKey(api)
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
     */
    private class Sealed(
        val payload: BackupPayload,
        val bytes: ByteArray,
    )

    private fun seal(key: ByteArray): Sealed {
        val payload = buildPayload()
        val bytes = json.encodeToString(BackupPayload.serializer(), payload).toByteArray()
        return Sealed(payload, BackupCrypto.sealWithKey(bytes, key))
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
    ): Result = apply(verify(input.readBytes(), authorization), clearExisting)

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
        require(DeviceStore(context).load() == null) {
            "This phone is already set up. Restore is only available before pairing."
        }
        require(bytes.size <= RestoreFlow.MAX_BACKUP_BYTES) {
            "that backup is larger than a phone backup can be (${bytes.size} bytes)"
        }

        // Provenance is already settled: the server refused a file this device did not
        // write, and the key only opens a file sealed for this device.
        val plain =
            try {
                BackupCrypto.openWithKey(bytes, authorization.backupKey)
            } catch (e: BackupCrypto.WrongPassphrase) {
                throw Unreadable(e)
            }

        val payload =
            try {
                json.decodeFromString(BackupPayload.serializer(), plain.decodeToString())
            } catch (e: SerializationException) {
                throw Unreadable(e)
            }

        require(payload.schema <= BackupPayload.SCHEMA) {
            "this backup was written by a newer version (schema ${payload.schema})"
        }
        require(payload.packageName == context.packageName) {
            "that backup belongs to ${payload.packageName}, not ${context.packageName}"
        }

        val backupDeviceId = payload.device?.deviceId
        require(backupDeviceId != null) { "that backup has no device identity in it" }
        require(backupDeviceId == authorization.deviceId) {
            "that backup belongs to a different phone; the code was issued for this one"
        }

        return Verified(
            prefFiles = payload.prefs.size,
            prefEntries = payload.prefs.values.sumOf { it.size },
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

        // Clear first, then write what the backup holds — unless the caller explicitly
        // asked to keep this phone's data, which the UI offers but does not default to.
        val cleared = if (clearExisting) clearLocalState() else 0

        val prefDir = File(context.applicationInfo.dataDir, "shared_prefs")
        var entries = 0
        var refusedPrefs = 0
        payload.prefs.forEach { (name, values) ->
            val safe = BackupConfinement.prefsName(prefDir, name)
            if (safe == null) {
                refusedPrefs += 1
                return@forEach
            }
            val prefs = context.getSharedPreferences(safe, Context.MODE_PRIVATE)
            val editor = prefs.edit().clear()
            values.forEach { (key, pref) ->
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

        var extras = 0
        var refusedExtras = 0
        payload.extras.forEach { (name, base64) ->
            val target = BackupConfinement.extraTarget(context.noBackupFilesDir, name, ::isExcludedFromBackup)
            if (target == null) {
                refusedExtras += 1
                return@forEach
            }
            target.parentFile?.mkdirs()
            target.writeBytes(Base64.decode(base64, Base64.NO_WRAP))
            extras += 1
        }

        val deviceRestored = payload.device?.let { restoreDevice(it) } ?: false
        val refused = refusedPrefs + refusedExtras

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

        return names.size
    }

    private fun buildPayload(): BackupPayload {
        val enrollment = DeviceStore(context).load()

        val device =
            enrollment?.let { stored ->
                // Unwrap so the key can be re-wrapped under the *next* install's Keystore
                // key; the wrapped blob itself is useless on the other side.
                val privateKey =
                    runCatching {
                        if (stored.wrappedPrivateKey.isNotBlank()) {
                            Base64.encodeToString(DeviceKeyVault.unwrap(stored.wrappedPrivateKey), Base64.NO_WRAP)
                        } else {
                            stored.privateKeyPkcs8Base64
                        }
                    }.getOrNull()

                privateKey?.let {
                    BackupDevice(
                        deviceId = stored.deviceId,
                        familyId = stored.familyId,
                        keyFingerprint = stored.keyFingerprint,
                        publicKeyPem = stored.publicKeyPem,
                        privateKeyPkcs8Base64 = it,
                        accessToken = stored.accessToken,
                        refreshToken = stored.refreshToken,
                        expiresAtEpochSeconds = stored.expiresAtEpochSeconds,
                        lastSyncAtEpochMillis = stored.lastSyncAtEpochMillis,
                    )
                }
            }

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
            .associateWith { name ->
                context
                    .getSharedPreferences(name, Context.MODE_PRIVATE)
                    .all
                    .mapNotNull { (key, value) -> BackupPref.of(value)?.let { key to it } }
                    .toMap()
            }.filterValues { it.isNotEmpty() }
    }

    private fun collectExtras(): Map<String, String> =
        context.noBackupFilesDir
            .walkTopDown()
            .filter { it.isFile && !isExcludedFromBackup(it.name) }
            .filter { it.length() <= MAX_EXTRA_BYTES }
            .associate {
                it.relativeTo(context.noBackupFilesDir).path to
                    Base64.encodeToString(it.readBytes(), Base64.NO_WRAP)
            }

    /**
     * The export's exclusion rule, applied on the way in as well as out.
     *
     * The list itself is [excludedFromBackup]; this is the question
     * [BackupConfinement.extraTarget] asks about each payload entry.
     */
    private fun isExcludedFromBackup(name: String): Boolean = name in excludedFromBackup

    private fun restoreDevice(device: BackupDevice): Boolean =
        runCatching {
            val privateKey = Base64.decode(device.privateKeyPkcs8Base64, Base64.NO_WRAP)
            val wrapped = DeviceKeyVault.wrap(privateKey)

            DeviceStore(context).save(
                Enrollment(
                    deviceId = device.deviceId,
                    familyId = device.familyId,
                    keyFingerprint = device.keyFingerprint,
                    publicKeyPem = device.publicKeyPem,
                    wrappedPrivateKey = wrapped,
                    privateKeyPkcs8Base64 = null, // the wrapped form replaces the legacy field
                    accessToken = device.accessToken,
                    refreshToken = device.refreshToken,
                    expiresAtEpochSeconds = device.expiresAtEpochSeconds,
                    lastSyncAtEpochMillis = device.lastSyncAtEpochMillis,
                ),
            )

            // Prove the round trip now rather than discovering it on the next sync.
            DeviceKeyVault.unwrap(wrapped).contentEquals(privateKey)
        }.getOrElse {
            Log.e(TAG, "device identity could not be restored", it)
            false
        }

    private fun appVersion(): String =
        runCatching {
            context.packageManager
                .getPackageInfo(context.packageName, 0)
                .versionName
                .orEmpty()
        }.getOrDefault("unknown")

    companion object {
        private const val TAG = "PD_BACKUP"
        private const val DEVICE_FILE = "device.json"
        private const val MAX_EXTRA_BYTES = 1_000_000L

        /**
         * What must not travel inside the app's own backup, applied on the way in as well
         * as out (see [BackupConfinement]): a payload that names one of these is a payload
         * this build did not write.
         */
        val excludedFromBackup: Set<String> =
            setOf(
                DEVICE_FILE,
                DatabaseKeyVault.FILE_NAME,
                LegacyMigration.EVENTS_FILE,
                LegacyMigration.POLICY_FILE,
                LegacyMigration.CAPTURES_FILE,
            )

        /** The same hash the server stores, so both sides name the file identically. */
        fun sha256Hex(bytes: ByteArray): String =
            java.security.MessageDigest
                .getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it) }
    }
}
