package com.jeffers.phonediary.backup

import com.jeffers.phonediary.data.PersonFacing

/**
 * The order a restore has to run in, as code rather than a comment.
 *
 * Four steps, and the order is the safety property:
 *
 *  1. **inspect** — the file has to be a key-sealed Phone Diary container this build
 *     can read, at a size a phone can hold. Nothing has been asked of the server yet,
 *     so a foreign, truncated or passphrase-locked file costs nothing.
 *  2. **digest** — the bytes hashed are the array that is opened below, not a second
 *     read of the same document provider. A file swapped between two reads would
 *     otherwise be named to the server as one thing and written as another.
 *  3. **spend** — the parent's one-time code releases this device's backup key. This is
 *     the first irreversible step; after it, only verification can still say no.
 *  4. **verify**, then **apply** — [BackupService.verify] opens and checks the payload
 *     and writes nothing; [BackupService.apply] is the only step that clears anything.
 *     A payload that fails verification therefore costs the code and nothing else, and
 *     the exception says so rather than inviting a retry with a spent code.
 *
 * Why the code cannot be held back until after verification: in key mode the key *is*
 * what verification needs, and the key is only released by spending the code. The
 * deferral is therefore everything the header can prove (steps 1–2), plus keeping every
 * destructive write behind verification (step 4). A passphrase-mode file — the one mode
 * whose payload could be checked before a code is involved — is refused up front,
 * because this path has no passphrase to offer and a refusal must not burn a code.
 */
internal class RestoreFlow<A, V, R>(
    private val digest: (ByteArray) -> String,
    private val spend: (String, String) -> A,
    private val verify: (ByteArray, A) -> V,
    private val apply: (V) -> R,
) {
    /** The payload could not be verified, and the code is gone by then. */
    class PayloadRejected(
        detail: String?,
        cause: Throwable,
    ) : Exception(rejectedMessage(detail), cause),
        PersonFacing

    /**
     * @throws BackupCrypto.NotBackup when the file is refused before anything is spent.
     * @throws PayloadRejected when the code is spent and the payload is not this phone's.
     */
    @Suppress("TooGenericExceptionCaught") // past the spend, every failure means the same thing
    fun restore(
        bytes: ByteArray,
        code: String,
    ): R {
        inspect(bytes)
        val authorization = spend(code, digest(bytes))
        val verified =
            try {
                verify(bytes, authorization)
            } catch (e: Exception) {
                throw PayloadRejected(e.message, e)
            }
        return apply(verified)
    }

    companion object {
        /**
         * A backup holds settings, small `noBackupFilesDir` extras and no key material;
         * sixty-four mebibytes is far above that and far below the point where reading
         * it into memory on a phone is the problem rather than the file.
         */
        const val MAX_BACKUP_BYTES: Int = 64 * 1024 * 1024

        /**
         * How many preference files, preferences and extra files a payload may carry.
         *
         * These are the entry-count half of the same refusal (R12-A2-03): a payload can be
         * small and still describe a structure that takes the phone minutes and a heap to walk.
         * The numbers are far above what this app writes — a dozen preference files, a few
         * hundred keys, a handful of icons — and far below anything that could be a bomb.
         */
        const val MAX_PREF_FILES: Int = 64

        const val MAX_PREF_ENTRIES: Int = 4_096

        const val MAX_EXTRAS: Int = 512

        /**
         * Everything the container can be asked before a code is spent on it.
         *
         * @throws BackupCrypto.NotBackup when [bytes] cannot be a backup this install
         *         can open, carrying the sentence to show the person holding the phone.
         */
        fun inspect(bytes: ByteArray): BackupCrypto.Envelope {
            if (bytes.isEmpty()) throw BackupCrypto.NotBackup("That file is empty.")
            if (bytes.size > MAX_BACKUP_BYTES) {
                throw BackupCrypto.NotBackup("That file is larger than a phone backup can be.")
            }
            val envelope = BackupCrypto.inspect(bytes)
            if (envelope.mode != BackupCrypto.Mode.KEY) {
                throw BackupCrypto.NotBackup(
                    "That backup is locked with a passphrase, not with the key a restore code releases.",
                )
            }
            return envelope
        }
    }
}

/**
 * What to tell the person holding the phone when the payload failed after the spend.
 *
 * The code is gone by then, so the sentence has to be honest about both halves: nothing
 * here was touched, and the thing that was used up cannot be reused.
 */
private fun rejectedMessage(detail: String?): String =
    (detail?.takeIf { it.isNotBlank() } ?: "That backup could not be verified.") +
        " Nothing on this phone was changed — but the restore code has been used, " +
        "so ask a parent for a new one."
