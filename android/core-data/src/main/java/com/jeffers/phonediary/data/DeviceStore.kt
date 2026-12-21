package com.jeffers.phonediary.data

import android.content.Context
import android.util.Log
import com.jeffers.phonediary.db.SecureErase
import com.jeffers.phonediary.security.DeviceKeyVault
import com.jeffers.phonediary.security.VaultDomains
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.time.LocalDate

/**
 * What this device knows about itself after pairing: which family it belongs
 * to, its Ed25519 identity, and the session it signs requests with.
 *
 * The file lives in the app's private no-backup directory, and *everything secret inside it*
 * is wrapped by a non-exportable Android Keystore key (see
 * [com.jeffers.phonediary.security.DeviceKeyVault]). The Ed25519 key was the first half of
 * that; the session tokens are the second (R10-ADV2-01). Each ciphertext is bound to its own
 * slot by a domain label, so the access token's ciphertext cannot be pasted into the field
 * that holds the device key. Copying this file off the device therefore yields ciphertext, not
 * a usable signing identity or a live session. An older enrollment — one written when the
 * tokens were plaintext — is migrated in place on first read.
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
    /** Android Keystore alias for the non-exportable ECDSA P-256 identity (empty for legacy devices). */
    val hardwareKeyAlias: String = "",
    /** base64(iv||ciphertext) wrapped by the Keystore key; see DeviceKeyVault. */
    val wrappedPrivateKey: String = "",
    /** Legacy field from before wrapping existed; migrated on first load. */
    val privateKeyPkcs8Base64: String? = null,
    /**
     * The session, in memory.
     *
     * Blank on disk: [DeviceStore] writes [wrappedAccessToken] and never this. It stays a
     * field because every caller — the API client, the pairing screen, the backup — reads the
     * token, and because an enrollment written before wrapping existed still has it in
     * plaintext, which is exactly what the migration path consumes.
     */
    val accessToken: String = "",
    val refreshToken: String? = null,
    /** AEAD-wrapped session tokens, bound to their own slots. Written, never read by callers. */
    val wrappedAccessToken: String = "",
    val wrappedRefreshToken: String = "",
    val expiresAtEpochSeconds: Long = 0,
    val lastSyncAtEpochMillis: Long = 0,
    /**
     * The policy revision this phone has actually received, 0 when none. A freshly
     * paired phone has none: the parent's policy is per device, so a new phone starts
     * unconfigured even when the family has published for another one. Without this the
     * setup screen said "Recording to …" — true of the sync, false of the recording — and
     * the parent's page showed nothing arriving.
     */
    val policyRevision: Int = 0,
    /**
     * Empty when the last sync was fine, otherwise one of [SyncProblem]'s values. Stored
     * so the setup screen can correct itself on a later launch: a phone whose family was
     * deleted still has its local file, and used to keep claiming it was recording.
     */
    val syncProblem: String = "",
    val syncProblemAtEpochMillis: Long = 0,
    /**
     * The day this phone stops being managed, as the signed policy stated it when the phone
     * was enrolled (R10-ADV8-05).
     *
     * Written once, at pairing, and never by a later policy: a date a parent can move is not a
     * promise to an eighteen-year-old. Blank means the family never set one.
     */
    val graduationAt: String = "",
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

/** Domain labels: one per slot, so a ciphertext only opens where it was written. */
internal object DeviceStoreDomains {
    const val PRIVATE_KEY: String = VaultDomains.DEVICE_PRIVATE_KEY
    const val ACCESS_TOKEN: String = VaultDomains.ACCESS_TOKEN
    const val REFRESH_TOKEN: String = VaultDomains.REFRESH_TOKEN
}

class DeviceStore(
    context: Context,
    private val wrapSecret: (ByteArray, String) -> String = DeviceKeyVault::seal,
    private val unwrapSecret: (String, String) -> ByteArray = { value, domain ->
        DeviceKeyVault.openTagged(value, domain).plaintext
    },
    private val isSealed: (String) -> Boolean = DeviceKeyVault::isDomainBound,
    private val keystoreAvailable: () -> Boolean = DeviceKeyVault::isAvailable,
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
            val migrated = migrate(stored)
            if (migrated !== stored || needsSealing(stored)) {
                runCatching { saveLocked(migrated) }.onFailure {
                    Log.e(DEVICE_STORE_TAG, "Could not persist the migrated enrollment", it)
                }
            }
            migrated
        }.onFailure {
            Log.e(DEVICE_STORE_TAG, "Could not read enrollment; treating it as unavailable", it)
        }.getOrNull()
    }

    /**
     * Brings a stored enrollment up to the current shape, in one pass.
     *
     * Two migrations live here and both are idempotent: the Ed25519 key goes from plaintext to
     * Keystore-wrapped, and the session tokens do the same. A failure leaves the record
     * unavailable until the Keystore returns; callers must not receive plaintext bearer
     * credentials merely because a legacy migration cannot complete.
     */
    private fun migrate(stored: Enrollment): Enrollment {
        val containsPlaintextSecret =
            stored.privateKeyPkcs8Base64 != null ||
                stored.accessToken.isNotBlank() ||
                !stored.refreshToken.isNullOrBlank()
        // A legacy record must not be exposed as a usable plaintext enrollment while the
        // Keystore is unavailable. Fail closed and leave the file for an explicit recovery or
        // re-enrollment path instead of handing bearer credentials to callers.
        check(!containsPlaintextSecret || keystoreAvailable()) {
            "cannot migrate plaintext enrollment while the Keystore is unavailable"
        }
        val afterKey =
            migrateLegacyEnrollment(
                stored = stored,
                canWrap = canWrapKey(stored),
                wrap = { bytes -> DeviceKeyVault.seal(bytes, DeviceStoreDomains.PRIVATE_KEY) },
            )
        return migrateLegacySession(afterKey, unwrapSecret)
    }

    /**
     * Whether the bytes on disk are in an older shape and have to be written back.
     *
     * [migrate] always returns a different value — its whole point is to hand the caller
     * unwrapped secrets in memory — so comparing the two would rewrite `device.json` with a
     * fresh IV, and therefore fresh bytes, on every single read. What actually needs writing
     * is a file that still holds a plaintext secret (a legacy key, or a token from before
     * wrapping existed) or a ciphertext that does not name its slot.
     */
    private fun needsSealing(stored: Enrollment): Boolean {
        val hasHardwareKey =
            stored.hardwareKeyAlias.isNotBlank() &&
                stored.privateKeyPkcs8Base64 == null &&
                stored.wrappedPrivateKey.isBlank()
        return (stored.wrappedPrivateKey.isBlank() && stored.privateKeyPkcs8Base64 != null) ||
            stored.accessToken.isNotBlank() ||
            !stored.refreshToken.isNullOrBlank() ||
            (!hasHardwareKey && !isSealed(stored.wrappedPrivateKey)) ||
            (stored.wrappedAccessToken.isNotBlank() && !isSealed(stored.wrappedAccessToken)) ||
            (stored.wrappedRefreshToken.isNotBlank() && !isSealed(stored.wrappedRefreshToken))
    }

    private fun canWrapKey(stored: Enrollment): Boolean =
        stored.wrappedPrivateKey.isBlank() && stored.privateKeyPkcs8Base64 != null && keystoreAvailable()

    fun save(enrollment: Enrollment) {
        AtomicFileStore.withLock(file) { saveLocked(enrollment) }
    }

    /**
     * Saves a freshly paired enrollment, refusing one that could never stay signed in.
     *
     * [save] is the plain writer used by migration and by callers that already hold a
     * record; this is the pairing path, and pairing is the one place where a session is
     * *created*. A session with no refresh token cannot survive its access token's hour,
     * so writing it would produce exactly the phone this card exists to prevent: paired,
     * apparently healthy, and back at setup an hour later with nothing in the log.
     *
     * Refusing here rather than trusting the caller means no pairing flow (the onboarding
     * screen, the zero-touch worker, the debug receiver, the recovery path) can persist a
     * session it could not renew, even if its sign-in did not go through
     * [PhoneDiaryApi.signInAnonymously].
     *
     * @throws ApiException with [ApiError.AUTH_SESSION_UNUSABLE] when the session is incomplete.
     */
    fun savePaired(enrollment: Enrollment) {
        enrollment.toSession().unusableException()?.let { unusable ->
            Log.e(
                DEVICE_STORE_TAG,
                "refusing to persist an enrollment whose session is unusable (${unusable.rawCode})",
            )
            throw unusable
        }
        save(enrollment)
    }

    private fun saveLocked(enrollment: Enrollment) {
        file.parentFile?.mkdirs()
        val stored = sealed(enrollment)
        val document = json.encodeToString(Enrollment.serializer(), stored)
        val replacesOther = replacesAnotherPhone(enrollment)
        // A re-pair replaces another phone's or family's secrets: destroy both the primary file
        // and any backup rather than copying the outgoing household's credentials into .bak.
        if (replacesOther) {
            AtomicFileStore.replaceErasingOld(file, document)
            SecureErase.erase(backupFile)
        } else {
            updateBackupLocked()
            AtomicFileStore.writeTextLocked(file, document)
        }
        restrictPermissions(file)
        if (backupFile.exists()) {
            restrictPermissions(backupFile)
        }
    }

    /**
     * Keeps the last known-good sealed document in [backupFile] for crash recovery, without ever
     * copying a legacy plaintext key or unsealed session token into the backup.
     */
    private fun updateBackupLocked() {
        val previousText = AtomicFileStore.readTextLocked(file) ?: return
        val previous =
            runCatching { json.decodeFromString(Enrollment.serializer(), previousText) }.getOrNull()
        if (previous == null || needsSealing(previous)) {
            SecureErase.erase(backupFile)
        } else {
            AtomicFileStore.writeTextLocked(backupFile, previousText)
        }
    }

    private fun restrictPermissions(target: File) {
        runCatching {
            target.setReadable(false, false)
            target.setReadable(true, true)
            target.setWritable(true, true)
        }
    }

    /**
     * True when what is on disk belongs to some other phone or household (R12-A2-06).
     *
     * Both answers that mean "not this device" lead here: a readable enrollment naming a
     * different `device_id` or `family_id`, and a file that cannot be decoded at all — [load]
     * already treats the second as "not paired", so the bytes are of no use to this install and
     * may be a previous family's.
     */
    private fun replacesAnotherPhone(incoming: Enrollment): Boolean {
        if (!file.exists()) return false
        val previous =
            AtomicFileStore.readTextLocked(file)?.let { text ->
                runCatching { json.decodeFromString(Enrollment.serializer(), text) }.getOrNull()
            } ?: return true
        val familyChanged =
            previous.familyId.isNotBlank() &&
                incoming.familyId.isNotBlank() &&
                previous.familyId != incoming.familyId
        return previous.deviceId != incoming.deviceId || familyChanged
    }

    /**
     * The form that goes to disk: secrets replaced by their ciphertext.
     *
     * There is no plaintext fallback. If the Keystore will not wrap a token, the save fails
     * instead of writing the token in the clear — the file is inside the app's private directory,
     * but "private" is not "encrypted", and a backup or a forensic image would carry a live
     * session. The caller sees the failure and can keep the phone paired in memory or ask for a
     * new sign-in; what it must not do is leave a token on disk that the next read would hand
     * back in the clear.
     */
    private fun sealed(enrollment: Enrollment): Enrollment {
        val access =
            if (enrollment.accessToken.isBlank()) {
                enrollment
            } else {
                enrollment.copy(
                    wrappedAccessToken =
                        wrapSecret(
                            enrollment.accessToken.toByteArray(Charsets.UTF_8),
                            DeviceStoreDomains.ACCESS_TOKEN,
                        ),
                    accessToken = "",
                )
            }
        val refresh = access.refreshToken
        if (refresh.isNullOrBlank()) return access.copy(refreshToken = null)
        return access.copy(
            wrappedRefreshToken =
                wrapSecret(refresh.toByteArray(Charsets.UTF_8), DeviceStoreDomains.REFRESH_TOKEN),
            refreshToken = null,
        )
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
            // Never trade a renewable session for one that is not. A refresh answer that
            // omits the token (or a caller that passes null) must keep the stored one:
            // dropping it would leave a session that dies at the access token's expiry,
            // which is the phone-returns-to-setup state this store refuses to create.
            val mergedRefresh = refreshToken?.takeIf { it.isNotBlank() } ?: current.refreshToken
            if (mergedRefresh.isNullOrBlank()) {
                Log.e(
                    DEVICE_STORE_TAG,
                    "refusing to store a session with no refresh token: it could never be renewed",
                )
                return@withLock
            }
            // Do not allow an older or identical refresh response to overwrite a newer rotated token.
            val identical = current.accessToken == accessToken && current.refreshToken == mergedRefresh
            val stale =
                current.expiresAtEpochSeconds > 0L &&
                    expiresAt > 0L &&
                    expiresAt < current.expiresAtEpochSeconds
            if (identical || stale) return@withLock
            saveLocked(
                current.copy(
                    accessToken = accessToken,
                    refreshToken = mergedRefresh,
                    expiresAtEpochSeconds = expiresAt,
                ),
            )
        }
    }

    /**
     * Writes the graduation date the first time, and refuses every later attempt.
     *
     * @return true when the value was stored now, false when one already existed or the
     *   enrollment is missing. A caller that gets false learns that the promise is older than
     *   this policy and does not get to replace it.
     */
    fun bindGraduationAtOnce(graduationAt: String): Boolean {
        val candidate = graduationAt.trim()
        if (candidate.isBlank() || !validGraduationDate(candidate)) return false
        return AtomicFileStore.withLock(file) {
            val current = loadLocked() ?: return@withLock false
            if (current.graduationAt.isNotBlank()) return@withLock false
            saveLocked(current.copy(graduationAt = candidate))
            true
        }
    }

    /** Accept only an ISO UTC date/date-time; malformed policy input must never become a latch. */
    private fun validGraduationDate(value: String): Boolean {
        val day = value.substringBefore('T').substringBefore(' ')
        return day.matches(Regex("""\d{4}-\d{2}-\d{2}""")) &&
            runCatching { LocalDate.parse(day) }.isSuccess
    }

    /**
     * Destroys the pairing file rather than unlinking it.
     *
     * Every path that clears an enrollment is a path where the phone is being handed on,
     * re-paired or reset — unenroll, export, "start over", a new pairing over an old one. A
     * `delete()` only removes the directory entry, so the wrapped Ed25519 key and the session
     * ciphertext stay in the file's blocks for anything that can read a filesystem; [SecureErase]
     * overwrites them first. What it cannot promise is physical erasure on flash, which is why
     * the Keystore key is destroyed on the same paths (R12-A2-06).
     */
    fun clear() {
        AtomicFileStore.withLock(file) {
            SecureErase.erase(file)
            SecureErase.erase(backupFile)
        }
    }

    fun isEnrolled(): Boolean = load() != null
}

/**
 * The PKCS#8 bytes of this enrollment's signing key, or null when they cannot be opened.
 *
 * One reader for the three places that need the key — the API client that signs uploads, the
 * overflow receipt, and the pairing screen that checks it can sign at all — so the slot label is
 * named once. A legacy enrollment whose key was wrapped before slots existed still opens: the
 * label is checked first, and an unlabelled value falls back to the empty label it was written
 * with (R12-A2-04).
 */
fun Enrollment.encodedPrivateKey(): ByteArray? =
    when {
        wrappedPrivateKey.isNotBlank() ->
            runCatching { DeviceKeyVault.openTagged(wrappedPrivateKey, DeviceStoreDomains.PRIVATE_KEY).plaintext }
                .onFailure { error -> Log.w(DEVICE_STORE_TAG, "the wrapped signing key could not be opened", error) }
                .getOrNull()
        privateKeyPkcs8Base64 != null -> decodeLegacyPrivateKey(privateKeyPkcs8Base64)
        else -> null
    }

/** A signing key stored in the clear by a schema-1 enrollment, base64-decoded. */
private fun decodeLegacyPrivateKey(base64: String): ByteArray? {
    val decoded =
        runCatching {
            java.util.Base64
                .getDecoder()
                .decode(base64)
        }
    return decoded.getOrNull()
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

/**
 * Reads an enrollment whose session tokens were stored in plaintext, and returns the in-memory
 * form with them unwrapped.
 *
 * A token that is already wrapped is unwrapped; a token that is not wrapped yet is kept as it
 * is, and the caller's next [DeviceStore.save] seals it. A wrapped token that refuses to open
 * is dropped rather than kept as ciphertext in a field the API would send as a bearer token: a
 * phone whose Keystore lost the key needs a new sign-in, not a request made with gibberish.
 */
fun migrateLegacySession(
    stored: Enrollment,
    unwrap: (String, String) -> ByteArray = { value, domain -> DeviceKeyVault.openTagged(value, domain).plaintext },
): Enrollment {
    val access =
        if (stored.wrappedAccessToken.isBlank()) {
            stored
        } else {
            runCatching {
                stored.copy(
                    accessToken =
                        String(
                            unwrap(stored.wrappedAccessToken, DeviceStoreDomains.ACCESS_TOKEN),
                            Charsets.UTF_8,
                        ),
                    wrappedAccessToken = "",
                )
            }.getOrElse {
                Log.w(DEVICE_STORE_TAG, "the wrapped access token could not be opened; asking for a new session", it)
                stored.copy(accessToken = "", wrappedAccessToken = "")
            }
        }
    if (access.wrappedRefreshToken.isBlank()) return access
    return runCatching {
        access.copy(
            refreshToken = String(unwrap(access.wrappedRefreshToken, DeviceStoreDomains.REFRESH_TOKEN), Charsets.UTF_8),
            wrappedRefreshToken = "",
        )
    }.getOrElse {
        Log.w(DEVICE_STORE_TAG, "the wrapped refresh token could not be opened", it)
        access.copy(refreshToken = null, wrappedRefreshToken = "")
    }
}
