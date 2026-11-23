package com.jeffers.phonediary.data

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
}
