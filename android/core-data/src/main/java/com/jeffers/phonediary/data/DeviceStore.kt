package com.jeffers.phonediary.data

import android.content.Context
import android.util.Log
import com.jeffers.phonediary.db.EraseResult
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
    /**
     * Which write produced this document, counted by [DeviceStore].
     *
     * A save is a read-modify-write: load, change one field, write the whole
     * document back. Two callers that load the same generation and each change a
     * different field would otherwise overwrite each other, keeping only the last
     * one's change. Every mutation re-reads inside the lock and refuses to write
     * over a generation newer than the one it based its value on; that is what
     * makes a stale concurrent save a no-op instead of a lost update. Zero for a
     * record written before this field existed.
     */
    val generation: Long = 0,
) {
    fun toSession(): Session =
        Session(
            accessToken = accessToken,
            refreshToken = refreshToken,
            userId = "",
            expiresAtEpochSeconds = expiresAtEpochSeconds,
        )

    /**
     * The parts of this record that cannot be re-derived: which device, which
     * family, and the key it signs with.
     *
     * Used to decide whether two documents are the same phone at all, so a
     * recovery never hands a caller a backup of a *different* enrollment.
     */
    internal fun sameIdentityAs(other: Enrollment): Boolean =
        deviceId == other.deviceId &&
            familyId == other.familyId &&
            keyFingerprint == other.keyFingerprint

    /**
     * This record with the in-memory session fields blanked: the shape a document has
     * once it has been sealed. What a copy of it is allowed to be, and what a
     * read-modify-write compares against.
     */
    internal fun withoutSession(): Enrollment = copy(accessToken = "", refreshToken = null)

    /**
     * True when this is the on-disk shape: no secret left in the clear.
     *
     * A document that still carries a plaintext key or an unwrapped token is not a
     * copy worth keeping, and writing it into one would spread the plaintext.
     */
    internal fun isSealed(): Boolean {
        val carriesPlaintextKey = privateKeyPkcs8Base64 != null
        return !carriesPlaintextKey && accessToken.isBlank() && refreshToken.isNullOrBlank()
    }
}

private const val DEVICE_STORE_TAG = "PD_DEVICE_STORE"

/**
 * What a read of this phone's enrollment found.
 *
 * `load()` answers with a record or null, and null has always meant "not paired" to
 * every caller. That conflation is one of the ways a phone that *is* paired ends up
 * showing the setup screen: a corrupt document, a Keystore entry that cannot be opened
 * any more and a genuinely fresh install were the same answer. The three are now
 * distinguishable, so the setup screen can say which one it is instead of implying the
 * phone was never set up.
 */
enum class EnrollmentLoad {
    /** Nothing has ever been written here: a fresh install. */
    ABSENT,

    /** The primary document was readable. */
    PRIMARY,

    /** The primary was unreadable and a sealed copy was used instead. */
    RECOVERED,

    /**
     * Records exist but none can be read: corrupt documents, or ones whose secrets the
     * Keystore can no longer open. Nothing is deleted in this case, so a repair can
     * still use whatever is there.
     */
    UNREADABLE,
}

/** One read of the enrollment: what it found, and what it could recover from it. */
data class LoadedEnrollment(
    val enrollment: Enrollment?,
    val outcome: EnrollmentLoad,
)

/**
 * A stored document, decoded, or null when it is not one.
 *
 * File-private rather than a member: the recovery copies are read as text, and this is the
 * one rule that decides whether what was read is an enrollment at all, shared by the loader
 * and the generation probe so both agree on what "readable" means.
 */
private fun decodeEnrollment(
    json: Json,
    text: String,
): Enrollment? = runCatching { json.decodeFromString(Enrollment.serializer(), text) }.getOrNull()

/** Domain labels: one per slot, so a ciphertext only opens where it was written. */
internal object DeviceStoreDomains {
    const val PRIVATE_KEY: String = VaultDomains.DEVICE_PRIVATE_KEY
    const val ACCESS_TOKEN: String = VaultDomains.ACCESS_TOKEN
    const val REFRESH_TOKEN: String = VaultDomains.REFRESH_TOKEN
}

// One mutation per stored field, by design: a whole-document save would undo a concurrent
// rotation, so each field has its own read-modify-write. The count is the design, not a
// tangle to split up.
@Suppress("TooManyFunctions")
class DeviceStore(
    context: Context,
    private val wrapSecret: (ByteArray, String) -> String = DeviceKeyVault::seal,
    private val unwrapSecret: (String, String) -> ByteArray = { value, domain ->
        DeviceKeyVault.openTagged(value, domain).plaintext
    },
    private val isSealed: (String) -> Boolean = DeviceKeyVault::isDomainBound,
    private val keystoreAvailable: () -> Boolean = DeviceKeyVault::isAvailable,
) {
    private val appContext: Context = context.applicationContext
    private val file = File(context.noBackupFilesDir, "device.json")
    private val backupFile = File(context.noBackupFilesDir, "device.json.bak")

    // A third line of defence behind the primary and .bak: the oldest copy, written
    // only when both of those are unreadable, and erased by clear() like the others.
    private val recoveryFile = File(context.noBackupFilesDir, "device.json.recovery")
    private val json =
        Json {
            ignoreUnknownKeys = true
            prettyPrint = false
        }

    /**
     * The record this store currently serves, as of the last read or write.
     *
     * Kept so a caller can tell whether what it loaded is still current, and updated
     * inside the store's lock so it is never a partial value.
     */
    @Volatile
    private var currentIdentity: Enrollment? = null

    fun load(): Enrollment? = AtomicFileStore.withLock(file) { loadLockedWithOutcome().enrollment }

    /**
     * The same read as [load], plus what it found: a fresh install, the primary, a
     * recovered copy, or records that exist but cannot be read.
     *
     * [load] stays the one call for every caller that only needs the record; this is for
     * the setup screen, which has to tell "never paired" from "paired, and unreadable".
     */
    fun loadWithOutcome(): LoadedEnrollment = AtomicFileStore.withLock(file) { loadLockedWithOutcome() }

    private fun loadLockedWithOutcome(): LoadedEnrollment {
        val copies = listOf(file, backupFile, recoveryFile)
        val documents =
            copies.map { copy ->
                Copy(
                    file = copy,
                    text = AtomicFileStore.readTextLocked(copy),
                )
            }
        val readable = documents.mapNotNull { copy -> copy.parse(json)?.let { copy to it } }
        val (source, stored) =
            readable.maxByOrNull { (_, enrollment) -> enrollment.generation } ?: run {
                reportUnreadable(documents)
                // A file that exists but cannot be decoded is not a fresh install. Say so,
                // and touch nothing: a transient read failure must leave the record for the
                // next attempt, and a repair path replaces it explicitly.
                val anyRecord = documents.any { copy -> copy.text != null }
                return LoadedEnrollment(
                    enrollment = null,
                    outcome = if (anyRecord) EnrollmentLoad.UNREADABLE else EnrollmentLoad.ABSENT,
                )
            }
        if (source.file != file) {
            Log.w(DEVICE_STORE_TAG, "device.json is unreadable; recovered the enrollment from ${source.file.name}")
        }
        currentIdentity = stored
        // Mirror the newest usable copy onto the primary, so a recovery is durable: the
        // next process must not have to find the same torn file again. The migration
        // write-back is the same kind of write, so both are one step.
        val migrated =
            runCatching {
                val migrated = migrate(stored)
                val needsWrite = source.file != file || needsSealing(stored)
                val written =
                    if (!needsWrite) {
                        null
                    } else {
                        // A refused write (a newer generation appeared meanwhile) is not a
                        // reason to hand back a value the caller would treat as current: the
                        // disk is newer than this read.
                        runCatching { saveLocked(migrated, base = stored.generation) }
                            .onFailure {
                                Log.e(DEVICE_STORE_TAG, "Could not persist the recovered enrollment", it)
                            }.getOrNull()
                            .also { written ->
                                if (written == null) {
                                    Log.w(
                                        DEVICE_STORE_TAG,
                                        "the enrollment changed while it was being read; the next read wins",
                                    )
                                }
                            }
                    }
                migrated.copy(generation = written ?: migrated.generation)
            }.onFailure {
                Log.e(DEVICE_STORE_TAG, "Could not read enrollment; treating it as unavailable", it)
            }.getOrNull()
        // The document parsed but its secrets could not be opened (a lost Keystore key):
        // the record is there and unusable, which is corruption the setup screen must not
        // present as a fresh install either.
        val outcome =
            when {
                migrated == null -> EnrollmentLoad.UNREADABLE
                source.file == file -> EnrollmentLoad.PRIMARY
                else -> EnrollmentLoad.RECOVERED
            }
        return LoadedEnrollment(enrollment = migrated, outcome = outcome)
    }

    /** One candidate document on disk: where it is, and what it said when read. */
    private class Copy(
        val file: File,
        val text: String?,
    ) {
        fun parse(json: Json): Enrollment? = text?.let { document -> decodeEnrollment(json, document) }
    }

    /**
     * Says why no copy could be used, without touching any of them.
     *
     * A file that exists but cannot be read is not "never paired": it is a corrupt
     * or foreign record, and the distinction is the whole reason this is logged.
     * Nothing is deleted here — a transient read failure must leave the record for
     * the next attempt, and a repair path (a new pairing) replaces it explicitly.
     */
    private fun reportUnreadable(documents: List<Copy>) {
        documents
            .filter { copy -> copy.text != null && copy.parse(json) == null }
            .forEach { copy ->
                Log.e(DEVICE_STORE_TAG, "${copy.file.name} is not a readable enrollment; kept for repair")
            }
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

    /**
     * Writes [enrollment] as the authoritative next generation, even if another
     * writer advanced the stored generation meanwhile.
     *
     * [save] refuses an older-generation snapshot so a stale writer cannot undo
     * newer changes. That is right for snapshots but wrong for a binding the
     * server has just confirmed: if a background refresh wrote the enrollment
     * while pairing was in flight, [save] would silently keep the old session on
     * disk while the caller reports success. This is the one place that must win,
     * so it takes the lock, keeps the disk's generation monotonic and writes the
     * caller's fields.
     *
     * @throws ApiException with [ApiError.AUTH_SESSION_UNUSABLE] when the session is incomplete.
     */
    fun replaceEnrollmentAuthoritatively(enrollment: Enrollment) {
        enrollment.toSession().unusableException()?.let { unusable ->
            Log.e(
                DEVICE_STORE_TAG,
                "refusing to persist an enrollment whose session is unusable (${unusable.rawCode})",
            )
            throw unusable
        }
        AtomicFileStore.withLock(file) {
            saveLocked(enrollment, base = null)
        }
    }

    /**
     * Renames this phone in the family, as a read-modify-write.
     *
     * A rename is one field, so it must not be expressed as "write back the document I
     * loaded a while ago": by the time the server call returns, the session may have been
     * rotated or a sync may have recorded a problem, and the snapshot would undo it.
     */
    fun rename(deviceName: String) {
        val name = deviceName.trim()
        if (name.isEmpty()) return
        AtomicFileStore.withLock(file) {
            val current = loadLockedWithOutcome().enrollment ?: return@withLock
            saveLocked(current.copy(deviceName = name), base = current.generation)
        }
    }

    /**
     * Writes [enrollment] as the authoritative document.
     *
     * Authoritative means "this is the state, not a change to it" (pairing, a re-pair) —
     * but not blind. A caller holding a document from an older generation is writing
     * back a snapshot, and would silently undo every change made since it read. That
     * case is refused: the newest state on disk wins, and the caller's next read sees
     * it. A document with no generation (a fresh pairing) is always accepted. Single
     * fields have their own mutations ([rename], [updateSession], …) for exactly this
     * reason.
     */
    fun save(enrollment: Enrollment) {
        AtomicFileStore.withLock(file) {
            if (enrollment.generation > 0 && enrollment.generation < newestStoredGeneration()) {
                Log.w(
                    DEVICE_STORE_TAG,
                    "refusing a stale enrollment save (generation ${enrollment.generation} < disk)",
                )
                return@withLock
            }
            saveLocked(enrollment, base = null)
        }
    }

    /**
     * Writes [enrollment] as the next generation.
     *
     * @param base the generation this value was derived from, or null for an
     *   authoritative write (pairing, a caller that just loaded the record itself).
     *   When the document on disk has moved past [base], the write is refused: the
     *   value is stale, and overwriting would silently undo whatever the newer
     *   write changed. Returns the written generation, or null when the write was
     *   refused.
     */
    private fun saveLocked(
        enrollment: Enrollment,
        base: Long?,
    ): Long? {
        // The next generation is derived from the record this write is based on, not
        // from whatever happens to be on disk: a stale writer must not be able to leap
        // over a newer one just by writing later. Only an authoritative write (base
        // null) takes the disk's generation into account.
        val current = newestStoredGeneration()
        if (base != null && current > base) return null
        val generation = maxOf(base ?: 0L, enrollment.generation, current.takeIf { base == null } ?: 0L) + 1
        val next = enrollment.copy(generation = generation)
        // Judged before sealing: a record with a live token is "the same phone", and the
        // sealed form is what gets written.
        val replacesOther = replacesAnotherPhone(next)
        val stored = sealed(next)
        val document =
            runCatching { json.encodeToString(Enrollment.serializer(), stored) }
                .getOrElse { error ->
                    // A refusal before any write: the previous document is untouched.
                    Log.e(DEVICE_STORE_TAG, "the enrollment could not be encoded; nothing was written", error)
                    return null
                }
        file.parentFile?.mkdirs()
        // Rotate before publishing: the primary is still the previous generation, which is
        // exactly the document a recovery copy should hold.
        if (replacesOther) {
            eraseCopies()
            AtomicFileStore.replaceErasingOld(file, document)
        } else {
            rotateCopiesLocked(enrollment)
            AtomicFileStore.writeTextLocked(file, document)
        }
        currentIdentity = stored
        restrictPermissions(file)
        listOf(backupFile, recoveryFile).filter { it.exists() }.forEach(::restrictPermissions)
        return generation
    }

    /** Destroys every stored copy: the outgoing household's secrets must not survive a re-pair. */
    private fun eraseCopies() {
        SecureErase.erase(backupFile)
        SecureErase.erase(recoveryFile)
    }

    /**
     * The highest generation any readable copy claims, 0 when none is readable.
     *
     * Read under the same lock as the write, so it is the newest state this process
     * can know about before it decides whether a save is stale.
     */
    private fun newestStoredGeneration(): Long =
        listOf(file, backupFile, recoveryFile)
            .mapNotNull { copy ->
                AtomicFileStore.readTextLocked(copy)?.let { text -> decodeEnrollment(json, text) }?.generation
            }.maxOrNull() ?: 0L

    /**
     * Keeps the two previous known-good sealed documents for crash recovery, without
     * ever copying a legacy plaintext key or unsealed session token into them.
     *
     * Runs before the new primary is written, so [file] is still the previous
     * generation. The copies only move when what is on disk is a usable, sealed
     * document of this same phone: a corrupt or foreign primary must not displace the
     * last good copy with garbage or with another family's identity.
     *
     * @param incoming the document about to become the primary, used to tell whether
     *   the stored record still belongs to this phone.
     */
    private fun rotateCopiesLocked(incoming: Enrollment) {
        val previousText = AtomicFileStore.readTextLocked(file) ?: return
        val previous = decodeEnrollment(json, previousText) ?: return
        if (!isCopyable(previous, incoming)) return
        val backupText = AtomicFileStore.readTextLocked(backupFile)
        val previousBackup = backupText?.let { text -> decodeEnrollment(json, text) }
        AtomicFileStore.writeTextLocked(backupFile, previousText)
        if (previousBackup != null && isCopyable(previousBackup, incoming)) {
            AtomicFileStore.writeTextLocked(recoveryFile, backupText)
        }
    }

    /**
     * Whether a stored document may be kept as a recovery copy for [incoming].
     *
     * The document must already be sealed, and it must be the same record being
     * written: a backup of a different device or family is not a recovery, it is a
     * stale identity that would be handed back as if it were current.
     */
    private fun isCopyable(
        stored: Enrollment,
        incoming: Enrollment,
    ): Boolean = stored.isSealed() && stored.sameIdentityAs(incoming)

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
     * The judgement uses the newest *readable* copy, not only the primary: a torn
     * primary is not evidence that the phone changed, and treating it as such would
     * erase the very backup that just recovered it. A file that cannot be decoded at
     * all, with no readable copy beside it, still counts as "not this device": the
     * bytes are of no use to this install and may be a previous family's.
     */
    private fun replacesAnotherPhone(incoming: Enrollment): Boolean {
        val copies = listOf(file, backupFile, recoveryFile)
        if (copies.none { it.exists() }) return false
        val previous =
            copies
                .mapNotNull { copy ->
                    AtomicFileStore.readTextLocked(copy)?.let { text -> decodeEnrollment(json, text) }
                }.maxByOrNull { it.generation } ?: return true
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
        // The in-memory token is the authority when it is present. When it is not, the
        // document already holds ciphertext from an earlier save: wrapping it again would
        // store one ciphertext inside another and grow the file on every write.
        val access =
            if (enrollment.accessToken.isNotBlank()) {
                enrollment.copy(
                    wrappedAccessToken =
                        wrapSecret(
                            enrollment.accessToken.toByteArray(Charsets.UTF_8),
                            DeviceStoreDomains.ACCESS_TOKEN,
                        ),
                    accessToken = "",
                )
            } else {
                enrollment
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
            val current = loadLockedWithOutcome().enrollment ?: return@withLock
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
                base = current.generation,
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
            val current = loadLockedWithOutcome().enrollment ?: return@withLock
            saveLocked(
                current.copy(syncProblem = problem, syncProblemAtEpochMillis = epochMillis),
                base = current.generation,
            )
        }
    }

    /**
     * Stores a rotated session as one atomic unit: the access token, the refresh token
     * and the expiry are written together by one locked read-modify-write.
     *
     * There is deliberately no way to write one without the other. [refreshToken] null or
     * blank keeps the stored one (a refresh answer may omit it); [accessToken] is what the
     * caller will actually send, so a blank one is refused rather than stored.
     *
     * An answer that is *older* is refused (a slower rotation must not undo a newer one),
     * and so is an identical one; a rotation that keeps the same expiry second but carries
     * new tokens is accepted, because that is exactly what a refresh inside the token's
     * last hour looks like.
     */
    fun updateSession(
        accessToken: String,
        refreshToken: String?,
        expiresAt: Long,
    ) {
        AtomicFileStore.withLock(file) {
            val current = loadLockedWithOutcome().enrollment ?: return@withLock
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
            if (accessToken.isBlank()) {
                Log.e(DEVICE_STORE_TAG, "refusing to store a session with no access token")
                return@withLock
            }
            // Do not allow an older refresh response to overwrite a newer rotated token.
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
                base = current.generation,
            )
        }
    }

    /**
     * Applies a parent-authorized recovery to the stored record: the server named the
     * same device and family back, and only the session and key material are new.
     *
     * Not a [save]. `save` is authoritative and replaces the whole document with the
     * caller's snapshot, which for a recovery would undo anything written while the
     * consume call was in flight (a rotated session, a sync mark) and would rewrite the
     * cached policy revision from a value the caller read before it. This is a
     * read-modify-write of exactly the fields the recovery RPC changes on its side:
     * the session, the signing key, the name, and the cleared sync problem.
     *
     * @return the stored record, or null when there is nothing to recover on this phone
     *   (no enrollment), or when the server's answer names a different device or family
     *   than the one stored. That last case is refused rather than written: a recovery
     *   must never move this phone's local data under another device's identity.
     */
    fun applyRecovery(
        deviceId: String,
        familyId: String,
        familyName: String,
        deviceName: String,
        keyFingerprint: String,
        publicKeyPem: String,
        hardwareKeyAlias: String,
        accessToken: String,
        refreshToken: String?,
        expiresAt: Long,
    ): Enrollment? =
        AtomicFileStore.withLock(file) {
            val current = loadLockedWithOutcome().enrollment ?: return@withLock null
            if (current.deviceId != deviceId || current.familyId != familyId) {
                Log.w(
                    DEVICE_STORE_TAG,
                    "refusing a recovery for a different device or family than the stored enrollment",
                )
                return@withLock null
            }
            val recovered =
                current.copy(
                    familyName = familyName.ifBlank { current.familyName },
                    deviceName = deviceName,
                    keyFingerprint = keyFingerprint,
                    publicKeyPem = publicKeyPem,
                    hardwareKeyAlias = hardwareKeyAlias,
                    wrappedPrivateKey = "",
                    privateKeyPkcs8Base64 = null,
                    accessToken = accessToken,
                    refreshToken = refreshToken?.takeIf { it.isNotBlank() } ?: current.refreshToken,
                    expiresAtEpochSeconds = expiresAt,
                    syncProblem = "",
                    syncProblemAtEpochMillis = 0,
                )
            // The session is being replaced, so it must be one that can be renewed; the
            // same refusal as savePaired, for the same reason.
            recovered.toSession().unusableException()?.let { unusable -> throw unusable }
            val generation = saveLocked(recovered, base = current.generation)
            if (generation == null) {
                Log.w(DEVICE_STORE_TAG, "the enrollment changed during recovery; nothing was written")
                return@withLock null
            }
            loadLockedWithOutcome().enrollment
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
            val current = loadLockedWithOutcome().enrollment ?: return@withLock false
            if (current.graduationAt.isNotBlank()) return@withLock false
            saveLocked(current.copy(graduationAt = candidate), base = current.generation) != null
        }
    }

    /** Accept only an ISO UTC date/date-time; malformed policy input must never become a latch. */
    private fun validGraduationDate(value: String): Boolean {
        val day = value.substringBefore('T').substringBefore(' ')
        return day.matches(Regex("""\d{4}-\d{2}-\d{2}""")) &&
            runCatching { LocalDate.parse(day) }.isSuccess
    }

    /**
     * Destroys the pairing files rather than unlinking them.
     *
     * Every path that clears an enrollment is a path where the phone is being handed on,
     * re-paired or reset — unenroll, export, "start over", a new pairing over an old one. A
     * `delete()` only removes the directory entry, so the wrapped Ed25519 key and the session
     * ciphertext stay in the file's blocks for anything that can read a filesystem; [SecureErase]
     * overwrites them first. What it cannot promise is physical erasure on flash, which is why
     * the Keystore key is destroyed on the same paths (R12-A2-06).
     *
     * All three copies go under one lock, and a copy that cannot be erased is retried once
     * before this fails: a partial clear would be the one state where the phone reports
     * "not paired" while a previous household's wrapped session is still on disk. The
     * in-memory identity is dropped whatever happens, so this process stops serving it.
     *
     * @throws IllegalStateException when a copy survived both attempts.
     */
    fun clear() {
        val outcome =
            AtomicFileStore.withLock(file) {
                currentIdentity = null
                listOf(file, backupFile, recoveryFile).map { copy ->
                    copy to erasePersistently(copy)
                }
            }
        val survivors = outcome.filter { (_, result) -> result != EraseResult.ERASED }.map { (copy, _) -> copy.name }
        check(survivors.isEmpty()) { "could not erase the enrollment: $survivors" }
    }

    /**
     * One erase, one retry, and the answer.
     *
     * A failed overwrite is usually a transient handle (a reader in another process, a
     * filesystem that was busy); a second attempt costs a few milliseconds and turns the
     * common case into a success. A file that is still there after that is a real failure.
     */
    private fun erasePersistently(copy: File): EraseResult {
        val first = SecureErase.eraseChecked(copy)
        if (first == EraseResult.ERASED) return first
        Log.w(DEVICE_STORE_TAG, "retrying the erase of ${copy.name}")
        return SecureErase.eraseChecked(copy)
    }

    fun isEnrolled(): Boolean = load() != null

    /** Signs a `device-session` recovery payload without mutating `device.json` on disk. */
    fun buildDeviceSessionRecoveryRequest(): String? {
        val enrollment =
            AtomicFileStore.withLock(file) {
                listOf(file, backupFile, recoveryFile)
                    .mapNotNull { copy ->
                        AtomicFileStore.readTextLocked(copy)?.let { text -> decodeEnrollment(json, text) }
                    }.maxByOrNull { it.generation }
            } ?: return null
        return DeviceSessionAssertions.buildRequest(enrollment, InstallId.of(appContext))
    }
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
