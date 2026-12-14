package com.jeffers.phonediary.data

import android.content.Context
import android.util.Log
import com.jeffers.phonediary.security.DeviceKeyVault
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * What this device knows about itself after pairing: which family it belongs
 * to, its Ed25519 identity, and the session it signs requests with.
 *
 * The file lives in the app's private no-backup directory, and the private key
 * inside it is wrapped by a non-exportable Android Keystore key (see
 * [com.jeffers.phonediary.security.DeviceKeyVault]) — so copying this file off
 * the device yields ciphertext, not a usable signing identity. An older
 * enrollment written before that change is migrated in place on first read.
 */
@Serializable
data class Enrollment(
    val deviceId: String,
    val familyId: String,
    /** The family's name, so the phone can say who it joined instead of "paired". */
    val familyName: String = "",
    /** What this phone is called in the family. Renamable, and remembered. */
    val deviceName: String = "",
    val keyFingerprint: String,
    val publicKeyPem: String,
    /** base64(iv||ciphertext) wrapped by the Keystore key; see DeviceKeyVault. */
    val wrappedPrivateKey: String = "",
    /** Legacy field from before wrapping existed; migrated on first load. */
    val privateKeyPkcs8Base64: String? = null,
    val accessToken: String,
    val refreshToken: String? = null,
    val expiresAtEpochSeconds: Long = 0,
    val lastSyncAtEpochMillis: Long = 0,
    /**
     * The policy revision this phone has actually received, 0 when none. A freshly
     * paired phone has none: the parent's policy is per device, so a new phone starts
     * unconfigured even when the family has published for another one. Without this the
     * setup screen said "Recording to …" — true of the sync, false of the recording —
     * and the parent's page showed nothing arriving.
     */
    val policyRevision: Int = 0,
    /**
     * Empty when the last sync was fine, otherwise one of [SyncProblem]'s values. Stored
     * so the setup screen can correct itself on a later launch: a phone whose family was
     * deleted still has its local file, and used to keep claiming it was recording.
     */
    val syncProblem: String = "",
    val syncProblemAtEpochMillis: Long = 0,
) {
    fun toSession(): Session =
        Session(
            accessToken = accessToken,
            refreshToken = refreshToken,
            userId = "",
            expiresAtEpochSeconds = expiresAtEpochSeconds,
        )
}

private const val DEVICE_STORE_TAG = "PD_DEVICE_STORE"

class DeviceStore(
    context: Context,
) {
    private val file = File(context.noBackupFilesDir, "device.json")
    private val backupFile = File(context.noBackupFilesDir, "device.json.bak")
    private val json =
        Json {
            ignoreUnknownKeys = true
            prettyPrint = false
        }

    fun load(): Enrollment? = AtomicFileStore.withLock(file) { loadLocked() }

    private fun loadLocked(): Enrollment? {
        val raw =
            listOf(file, backupFile)
                .asSequence()
                .mapNotNull(AtomicFileStore::readTextLocked)
                .firstNotNullOfOrNull { candidate ->
                    runCatching { json.decodeFromString(Enrollment.serializer(), candidate) }.getOrNull()
                } ?: return null
        return runCatching {
            val stored = raw
            val canWrap =
                stored.wrappedPrivateKey.isBlank() &&
                    stored.privateKeyPkcs8Base64 != null &&
                    DeviceKeyVault.isAvailable()
            val migrated =
                migrateLegacyEnrollment(
                    stored = stored,
                    canWrap = canWrap,
                    wrap = DeviceKeyVault::wrap,
                )
            if (canWrap && migrated === stored) {
                Log.w(DEVICE_STORE_TAG, "Keystore migration deferred; preserving enrollment")
            }
            if (migrated !== stored) {
                runCatching { saveLocked(migrated) }.onFailure {
                    Log.e(DEVICE_STORE_TAG, "Could not persist Keystore enrollment migration", it)
                }
            }
            migrated
        }.onFailure {
            Log.e(DEVICE_STORE_TAG, "Could not read enrollment; treating it as unavailable", it)
        }.getOrNull()
    }

    fun save(enrollment: Enrollment) {
        AtomicFileStore.withLock(file) { saveLocked(enrollment) }
    }

    private fun saveLocked(enrollment: Enrollment) {
        val encoded = json.encodeToString(Enrollment.serializer(), enrollment)
        // Keep the last known-good document separately. If a damaged file is supplied by a
        // restore tool or a filesystem loses a rename, the next launch can recover the
        // enrollment instead of silently returning to setup.
        AtomicFileStore.readTextLocked(file)?.let { previous ->
            runCatching { json.decodeFromString(Enrollment.serializer(), previous) }
                .onSuccess { AtomicFileStore.writeTextLocked(backupFile, previous) }
        }
        AtomicFileStore.writeTextLocked(file, encoded)
        runCatching {
            file.setReadable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
        }
    }

    fun markSynced(
        epochMillis: Long,
        policyRevision: Int,
    ) {
        AtomicFileStore.withLock(file) {
            val current = loadLocked() ?: return@withLock
            // A successful sync is the only proof that a previous problem is over. The
            // revision comes from the same response, so "set up" and "recording" can be
            // told apart on the next launch without asking the server again.
            saveLocked(
                current.copy(
                    lastSyncAtEpochMillis = epochMillis,
                    policyRevision = policyRevision,
                    syncProblem = "",
                    syncProblemAtEpochMillis = 0,
                ),
            )
        }
    }

    /**
     * Records that the server refused this device, so the next launch can say so instead
     * of repeating "This phone is set up". Returns nothing: failing to write the note
     * must not turn a sync into a crash.
     */
    fun markSyncProblem(
        problem: String,
        epochMillis: Long = System.currentTimeMillis(),
    ) {
        AtomicFileStore.withLock(file) {
            val current = loadLocked() ?: return@withLock
            saveLocked(current.copy(syncProblem = problem, syncProblemAtEpochMillis = epochMillis))
        }
    }

    fun updateSession(
        accessToken: String,
        refreshToken: String?,
        expiresAt: Long,
    ) {
        AtomicFileStore.withLock(file) {
            val current = loadLocked() ?: return@withLock
            // Do not allow an older refresh response to overwrite a newer rotated token.
            if (current.accessToken == accessToken && current.refreshToken == refreshToken) return@withLock
            saveLocked(
                current.copy(
                    accessToken = accessToken,
                    refreshToken = refreshToken,
                    expiresAtEpochSeconds = expiresAt,
                ),
            )
        }
    }

    fun clear() {
        AtomicFileStore.withLock(file) {
            file.delete()
            backupFile.delete()
        }
    }

    fun isEnrolled(): Boolean = load() != null
}

/**
 * Attempts the legacy plaintext-key migration without making a temporary Keystore failure look
 * like an unpaired phone. The original enrollment remains readable and can be retried later.
 */
fun migrateLegacyEnrollment(
    stored: Enrollment,
    canWrap: Boolean,
    wrap: (ByteArray) -> String,
): Enrollment {
    if (!canWrap || stored.wrappedPrivateKey.isNotBlank() || stored.privateKeyPkcs8Base64 == null) {
        return stored
    }
    return runCatching {
        stored.copy(
            wrappedPrivateKey =
                wrap(
                    java.util.Base64
                        .getDecoder()
                        .decode(stored.privateKeyPkcs8Base64),
                ),
            privateKeyPkcs8Base64 = null,
        )
    }.getOrDefault(stored)
}
