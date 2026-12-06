package com.jeffers.phonediary.data

/**
 * Marks a failure whose message is already a sentence for the person holding the phone.
 *
 * The restore path knows things [ErrorText] cannot: that the code has been spent by the
 * time a payload is refused, that nothing on the phone was touched. Those sentences must
 * reach the screen unchanged — replacing one with a generic "the backup wasn't restored"
 * would hide the half that says a parent has to issue a new code.
 */
interface PersonFacing

/**
 * What to say to a person when the server refuses something.
 *
 * The pairing screen used to show `error.message`, which is the server's own word —
 * `NOT_FOUND` — to a parent holding her daughter's phone. A code is a diagnosis, not a
 * sentence, and every one of them has an action attached.
 *
 * Pure, so the whole table can be tested without an Android runtime; the test also
 * asserts that no output contains a raw `PT…` code or a screaming-snake constant, which
 * is what made the original reachable.
 */
object ErrorText {
    /** Text for a pairing attempt. `null` means "we do not know", and says so. */
    fun forPairing(error: Throwable?): String =
        when (error) {
            is ApiException ->
                when (error.error) {
                    ApiError.NOT_FOUND ->
                        "That code isn't one we know. Check the letters, and ask for a new code if it still fails."
                    ApiError.EXPIRED ->
                        "That code has expired. Codes last 15 minutes — ask the parent for a fresh one."
                    ApiError.CONFLICT_STATE ->
                        "This phone is already set up for a family. Ask the parent to remove it before pairing again."
                    ApiError.VALIDATION_FAILED ->
                        "That wasn't a pairing code. They are 8 characters, like ABCD-EFGH."
                    ApiError.PAYLOAD_TOO_LARGE ->
                        "That was too long to be a pairing code."
                    ApiError.UNAUTHENTICATED ->
                        "This phone couldn't be signed in. Check the connection and try again."
                    ApiError.FORBIDDEN ->
                        "This phone isn't allowed to join that family. Ask the parent for a new code."
                    ApiError.RATE_LIMITED ->
                        "Too many attempts just now. Wait a minute, then try again."
                    ApiError.STALE_REVISION ->
                        "The parent's settings changed while this phone was syncing. " +
                            "It will catch up on the next check-in."
                    ApiError.POLICY_INVALID ->
                        "The parent's settings couldn't be applied to this phone. Ask them to save them again."
                    ApiError.UNKNOWN ->
                        "That didn't work. Check the connection and try again."
                }
            null -> "That didn't work. Check the connection and try again."
            else -> "That didn't work. Check the connection and try again."
        }

    /**
     * Text for saving the child's own copy. "Could not save the file: FORBIDDEN" was
     * what a stale enrollment produced, and it names a server concept at the person the
     * file is for — who has no way to act on it.
     */
    fun forExport(error: Throwable?): String =
        when ((error as? ApiException)?.error) {
            ApiError.FORBIDDEN, ApiError.UNAUTHENTICATED ->
                "This phone's setup has expired, so the diary cannot be read. Pair this phone " +
                    "again, then save your copy."
            null -> "Could not save the file: ${error?.message ?: "unknown error"}"
            else -> "Could not read the diary just now. Try again in a minute."
        }

    fun forRename(error: Throwable?): String =
        when ((error as? ApiException)?.error) {
            ApiError.VALIDATION_FAILED -> "Give the phone a name of 1 to 60 characters."
            ApiError.FORBIDDEN -> "Only this phone or a parent can rename it."
            ApiError.NOT_FOUND -> "This phone is no longer in the family. Pair it again."
            ApiError.UNKNOWN, null -> "The name wasn't saved. Check the connection and try again."
            else -> "The name wasn't saved. Try again in a moment."
        }

    /**
     * Text for restoring a backup on a phone that is being set up again.
     *
     * Everything the restore path can say for itself ([PersonFacing]) is passed through:
     * by the time a payload is refused, the one-time code has been spent, and the screen
     * has to keep saying so. What is classified here is the rest — a server refusal,
     * which arrives as a code, and a platform failure, which used to arrive as
     * `Permission denied` or `open failed: ENOENT (No such file or directory)`.
     */
    fun forImport(error: Throwable?): String =
        when {
            error is PersonFacing -> error.message ?: "The backup wasn't restored."
            error is ApiException ->
                when (error.error) {
                    ApiError.NOT_FOUND ->
                        "That restore code isn't one we know. Check the letters, and ask a parent for a new one."
                    ApiError.EXPIRED ->
                        "That restore code has expired. Codes last 15 minutes — ask a parent for a fresh one."
                    ApiError.CONFLICT_STATE ->
                        "That restore code has already been used. Each code restores one phone, once."
                    ApiError.VALIDATION_FAILED ->
                        "That wasn't a restore code. Ask a parent to read the whole code out again."
                    ApiError.FORBIDDEN ->
                        "That restore code isn't for this phone. Ask a parent to issue one for it."
                    ApiError.UNAUTHENTICATED ->
                        "This phone couldn't be signed in to restore. Check the connection and try again."
                    ApiError.RATE_LIMITED ->
                        "Too many attempts just now. Wait a minute, then try again."
                    ApiError.PAYLOAD_TOO_LARGE ->
                        "That file is larger than a phone backup can be. Ask a parent for a fresh one."
                    ApiError.STALE_REVISION ->
                        "Something changed in the family while this restore ran. Ask a parent for a new code."
                    ApiError.POLICY_INVALID ->
                        "The settings inside that backup couldn't be checked. Ask a parent for a new code."
                    ApiError.UNKNOWN ->
                        "The backup wasn't restored. Check the connection and try again."
                }
            else -> "The backup wasn't restored. Check that the file is still on this phone, then try again."
        }
}
