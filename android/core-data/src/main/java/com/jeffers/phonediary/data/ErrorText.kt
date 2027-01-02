package com.jeffers.phonediary.data

import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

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
                    ApiError.AUTH_SESSION_INVALID ->
                        "This phone received an incomplete sign-in response. Check the connection and try pairing again."
                    ApiError.AUTH_SESSION_UNUSABLE ->
                        "The server gave this phone a sign-in it could not keep using, so pairing has to start over. Try again in a moment."
                    ApiError.AUTH_REFRESH_FAILED ->
                        "This phone's sign-in ran out and could not be renewed. Pair it again with a new code."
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
     * Text for a recovery code that was refused, by the typed refusal the server's own
     * envelope carried.
     *
     * Recovery is not pairing, and reusing the pairing sentences said the wrong thing: on a
     * CONFLICT_STATE the parent was told to remove the device, which destroys exactly the
     * continuity the recovery code exists to restore (14-incident-runbooks says never to).
     * Every sentence here says what is true of the code or of this install record and what
     * to do next, and none of them suggests clearing this phone: a refusal never costs the
     * local diary, policy or acknowledgements.
     */
    fun forRecovery(refusal: RecoveryRefusal): String =
        when (refusal) {
            RecoveryRefusal.EXPIRED ->
                "That recovery code has expired. Codes last 15 minutes — ask the parent for a fresh one."
            RecoveryRefusal.REVOKED_OR_SUPERSEDED ->
                "That recovery code was cancelled or replaced by a newer one. Ask the parent to issue a code again from this phone's page."
            RecoveryRefusal.CONSUMED ->
                "That recovery code has already been used. Each code works once — ask the parent for a fresh one."
            RecoveryRefusal.UNKNOWN_CODE ->
                "That code isn't one we know. Check the letters, and ask the parent for a fresh one if it still fails."
            RecoveryRefusal.DEVICE_MISSING ->
                "This phone's record is no longer in the family the code was for. Ask the parent to open this phone's page in the portal."
            RecoveryRefusal.INSTALL_ID_NOT_THIS_DEVICE ->
                "This code was issued for a different phone, or this phone's install record is duplicated. " +
                    "Ask the parent to issue the code from this phone's own page in the portal."
            RecoveryRefusal.INSTALL_ID_MISMATCH ->
                "This phone's install record doesn't match the one that code was issued for. " +
                    "Ask the parent for a new code from this phone's page in the portal."
            RecoveryRefusal.KEY_CONFLICT ->
                "This phone's key is already registered to another phone in the family. Ask the parent to check the household's phones in the portal."
            RecoveryRefusal.CALLER_ALREADY_BOUND ->
                "This phone is already connected as a different device. Ask the parent to check the household's phones in the portal."
            RecoveryRefusal.INVALID_REQUEST ->
                "That wasn't a recovery code. They are 8 characters, like ABCD-EFGH."
            RecoveryRefusal.UNAUTHENTICATED ->
                "This phone couldn't be signed in. Check the connection and try again."
            RecoveryRefusal.OTHER ->
                "That didn't work. Check the connection and try again."
        }

    /**
     * Text for a recovery code that was refused, from whatever the caller caught.
     *
     * The typed refusal is the ordinary case; a transport failure or a session the server
     * would not accept is classified the same way pairing's is, because those are the same
     * failures.
     */
    fun forRecovery(error: Throwable?): String =
        when (error) {
            is RecoveryRefused ->
                forRecovery(error.refusal)
            is ApiException ->
                when (error.error) {
                    ApiError.UNAUTHENTICATED, ApiError.AUTH_SESSION_INVALID ->
                        "This phone couldn't be signed in. Check the connection and try again."
                    ApiError.AUTH_SESSION_UNUSABLE ->
                        "The server gave this phone a sign-in it could not keep using, so recovery stopped. Try again in a moment."
                    ApiError.RATE_LIMITED ->
                        "Too many attempts just now. Wait a minute, then try again."
                    ApiError.VALIDATION_FAILED ->
                        "That wasn't a recovery code. They are 8 characters, like ABCD-EFGH."
                    ApiError.PAYLOAD_TOO_LARGE -> "That was too long to be a recovery code."
                    else -> "That didn't work. Check the connection and try again."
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
            ApiError.FORBIDDEN, ApiError.AUTH_REFRESH_FAILED, ApiError.AUTH_SESSION_INVALID, ApiError.UNAUTHENTICATED ->
                "This phone's setup has expired, so the diary cannot be read. Pair this phone " +
                    "again, then save your copy."
            null -> "Could not save the file. Check available storage and try again."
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
     * Text for restoring a backup on a phone that is being set up again, once the code has
     * been accepted: what went wrong with the server, or with the file.
     *
     * The restore screen calls [forRestore], which answers for the code itself and hands
     * everything it cannot name here, so a sentence written below is reachable from both.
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
                    ApiError.AUTH_SESSION_INVALID ->
                        "This phone received an incomplete sign-in response while restoring. Check the connection and try again."
                    ApiError.AUTH_SESSION_UNUSABLE ->
                        "The server gave this phone a sign-in it could not keep using, so the restore stopped. Ask a parent for a new code."
                    ApiError.AUTH_REFRESH_FAILED ->
                        "This phone's sign-in ran out while restoring and could not be renewed. Ask a parent for a new code."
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

    /**
     * Text for a re-pair that did not go through.
     *
     * A re-pair is [EnrollmentService.rePair][com.jeffers.phonediary.pairing.EnrollmentService]
     * -- a phone that already remembers a device asking to be reconnected to it -- so its
     * refusals are neither pairing's nor recovery's. The sentences that matter most are the
     * ones where the server could not confirm the remembered device: they have to say that
     * nothing was changed, because the alternative reading ("it half-worked") is what makes
     * someone try again and again.
     */
    fun forRePair(error: Throwable?): String =
        when {
            error is PersonFacing -> error.message ?: "That didn't work. Try again in a moment."
            (error as? ApiException)?.error == ApiError.NOT_FOUND ->
                "That code isn't one we know. Check the letters, and ask the parent for a new one."
            (error as? ApiException)?.error == ApiError.EXPIRED ->
                "That code has expired. Codes last 15 minutes — ask the parent for a fresh one."
            (error as? ApiException)?.error == ApiError.CONFLICT_STATE ->
                "This phone couldn't be reconnected with that code. The parent can check this " +
                    "phone's page, or issue a recovery code for it instead."
            (error as? ApiException)?.error == ApiError.FORBIDDEN ->
                "This phone isn't allowed to reconnect to that family. Ask the parent for a new code."
            // Messages this phone wrote itself (a server that did not reuse the remembered
            // row, a missing enrollment) are already sentences and are kept.
            error != null && error !is ApiException -> error.message ?: "That didn't work."
            else -> "That didn't work. Check the connection and try again."
        }

    /**
     * Text for the restore code itself, on a phone being set up again.
     *
     * This is the one refusal the import table cannot name. A restore code is single-use,
     * lives fifteen minutes, and restores only a file the same phone wrote, so all three
     * ways it stops working arrive as one answer — deliberately, because a server that
     * said "that one existed but expired" would tell a stranger which half of a guess was
     * right. The sentence therefore names all three and the single action that fixes any
     * of them, rather than inventing a distinction this phone cannot make.
     *
     * Everything else is [forImport]'s vocabulary. A second table here would be a second
     * place for the same refusals to drift apart, and the shapes are identical: a session
     * that could not be created, a rate limit, a platform failure that is not the code's
     * fault.
     */
    fun forRestore(error: Throwable?): String =
        when {
            // Already a sentence for this person: a code of the wrong length, a file that
            // is not a backup, a payload refused after the code had been spent.
            error is PersonFacing -> error.message ?: "That restore code wasn't accepted."
            (error as? ApiException)?.error == ApiError.NOT_FOUND ->
                "That restore code wasn't accepted. A code works once, lasts 15 minutes, and " +
                    "restores only a file this phone wrote — ask a parent for a new one."
            else -> forImport(error)
        }

    /**
     * Text for asking a parent for more time, from the screen an app is blocking.
     *
     * This is the one screen a child reaches while something is already being refused,
     * so a sentence here has two jobs: say why the request did not leave, and say
     * plainly that the limit is still in force. The alternative — a message that only
     * reported the failure — let a child read "something went wrong" as "the time was
     * granted anyway" and try the app again expecting it to open. Nothing in this table
     * repeats a `PT…` code, a host name, or the platform's own `connect timed out`.
     *
     * [PersonFacing] failures pass through unchanged for the same reason as [forImport]:
     * a refusal the phone wrote for the person holding it is already the whole answer,
     * and replacing it with a generic sentence would drop the action it carries.
     */
    fun forTimeRequest(error: Throwable?): String =
        when {
            error is PersonFacing -> error.message ?: "The request didn't get through. Your limit still applies."
            error is ApiException ->
                when (error.error) {
                    ApiError.AUTH_SESSION_INVALID ->
                        "This phone received an incomplete sign-in response, so the request could not be sent. " +
                            "Your limit still applies — try pairing again."
                    ApiError.AUTH_SESSION_UNUSABLE ->
                        "This phone's sign-in could not be kept up to date, so the request could not be sent. " +
                            "Your limit still applies — ask a parent to pair the phone again."
                    ApiError.AUTH_REFRESH_FAILED ->
                        "This phone's sign-in ran out and could not be renewed, so the request could not be sent. " +
                            "Your limit still applies — a parent can pair the phone again."
                    ApiError.UNAUTHENTICATED ->
                        "This phone's sign-in has expired, so the request couldn't be sent. " +
                            "Your limit still applies — a parent can pair the phone again."
                    ApiError.FORBIDDEN ->
                        "This phone isn't allowed to ask for more time. " +
                            "Your limit still applies — ask a parent directly."
                    ApiError.NOT_FOUND ->
                        "That block isn't open any more, so there was nothing to ask about. " +
                            "Your limit still applies — try again from this screen."
                    ApiError.EXPIRED ->
                        "The request took too long to reach your family. " +
                            "Your limit still applies — try again, or ask a parent directly."
                    ApiError.CONFLICT_STATE ->
                        "A request is already waiting for an answer. " +
                            "Your limit still applies until a parent replies."
                    ApiError.STALE_REVISION ->
                        "The limits changed while the request was sending. " +
                            "Your limit still applies — ask again from this screen."
                    ApiError.PAYLOAD_TOO_LARGE ->
                        "That note was too long to send. " +
                            "Your limit still applies — shorten it and try again."
                    ApiError.VALIDATION_FAILED ->
                        "That reason couldn't be sent. " +
                            "Your limit still applies — pick a shorter one and try again."
                    ApiError.POLICY_INVALID ->
                        "Your family's limits couldn't be read just now. " +
                            "Your limit still applies — ask a parent directly."
                    ApiError.RATE_LIMITED ->
                        "You've asked a few times in a row. " +
                            "Your limit still applies — wait a minute, then try again."
                    ApiError.UNKNOWN ->
                        "The request didn't get through. " +
                            "Your limit still applies — try again, or ask a parent directly."
                }
            // Checked before the generic IOException below, because both extend it and a
            // sentence about the wrong cause sends the child looking in the wrong place:
            // a name lookup that never answered is an offline phone, not a slow server.
            error is UnknownHostException ->
                "This phone can't reach the internet right now. Your limit still applies — " +
                    "try again when you have a signal, or ask a parent directly."
            error is SocketTimeoutException ->
                "The request took too long to answer. " +
                    "Your limit still applies — try again, or ask a parent directly."
            error is ConnectException ->
                "This phone couldn't connect to your family just now. " +
                    "Your limit still applies — try again, or ask a parent directly."
            error is IOException ->
                "This phone lost its connection before the request arrived. " +
                    "Your limit still applies — try again, or ask a parent directly."
            // `null` lands here with the rest: the caller has a failure but no detail to
            // classify, and inventing a cause would be worse than saying we do not know.
            else ->
                "Something went wrong sending the request. " +
                    "Your limit still applies — ask a parent directly."
        }

    /**
     * Plain-language text for general async card/action failures.
     *
     * Classifies [ApiException] and common network [IOException] causes into safe sentences and
     * falls back to [fallback] without ever interpolating raw [Throwable.message] or server codes.
     */
    fun forUi(
        error: Throwable?,
        fallback: String = "Something went wrong. Please try again.",
    ): String {
        val safeFallback = fallback.ifBlank { "Something went wrong. Please try again." }
        return when (error) {
            is ApiException ->
                when (error.error) {
                    ApiError.FORBIDDEN,
                    ApiError.AUTH_REFRESH_FAILED,
                    ApiError.AUTH_SESSION_INVALID,
                    ApiError.AUTH_SESSION_UNUSABLE,
                    ApiError.UNAUTHENTICATED,
                    -> "This phone's setup has expired. Pair this phone again, then try again."
                    ApiError.RATE_LIMITED -> "Too many attempts just now. Wait a minute, then try again."
                    ApiError.NOT_FOUND -> "This phone is no longer in the family. Ask a parent to check the portal."
                    else -> safeFallback
                }
            is UnknownHostException ->
                "This phone can't reach the internet right now. Check the connection and try again."
            is SocketTimeoutException ->
                "That took too long to answer. Check the connection and try again."
            is ConnectException, is IOException ->
                "This phone lost its connection. Check the connection and try again."
            else -> safeFallback
        }
    }

    /**
     * Maps a raw diagnostic detail or internal error token into a safe plain sentence.
     *
     * Raw tokens (such as exception names, HTTP statuses, or snake_case error keys) are never
     * echoed to the screen.
     */
    @Suppress("UnusedParameter")
    fun forDetail(
        detail: String?,
        fallback: String = "Something went wrong. Please try again.",
    ): String = fallback.ifBlank { "Something went wrong. Please try again." }
}
