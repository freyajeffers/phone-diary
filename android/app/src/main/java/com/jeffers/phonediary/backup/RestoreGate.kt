package com.jeffers.phonediary.backup

import com.jeffers.phonediary.data.PairingCode
import com.jeffers.phonediary.data.PersonFacing
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.Session
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The parent's permission to restore, spent once.
 *
 * Nothing about this survives the call: the code is consumed server-side, the session
 * used to spend it is thrown away, and no flag is written to disk. That is the point
 * — a "remember this device" or a local PIN would be a credential the phone's user
 * could reuse to overwrite their own diary, and the phone's user is exactly who must
 * not be able to do that unasked.
 *
 * The code does not authorise *any* backup: [Authorization.deviceId] must match the
 * identity inside the file, so a code issued for this phone cannot restore a
 * different phone's history over it.
 *
 * Call order matters and is enforced by [RestoreFlow]: the file's header is inspected
 * before [consume] is called, so a file that is not a key-sealed backup of this app
 * never costs a parent a code. What cannot be checked before [consume] is the payload
 * itself — the key this call releases is the only thing that opens it — so the steps
 * after it ([BackupService.verify] then [BackupService.apply]) are ordered to leave the
 * phone untouched if the payload turns out not to be this device's.
 *
 * [consume] also refuses to hand back an authorization the server did not mark as
 * verified (R12-A2-03): the key is released with `backup_verified = false` when the
 * server does not recognise the file as one this device wrote, and an authorization is
 * the only thing a restore acts on. Refusing here means no caller can spend the key on
 * an unverified file even if it forgets the check `BackupService.verify` also makes.
 */
class RestoreGate(
    private val api: PhoneDiaryApi,
) {
    data class Authorization(
        val deviceId: String,
        val familyId: String,
        /** The key Supabase holds for this device, released only for this code. */
        val backupKey: ByteArray,
        /** True when the server recognised the file as one this device wrote. */
        val backupVerified: Boolean,
    )

    /**
     * Every way [consume] can fail, as one type.
     *
     * The three are kept apart because each names a different thing to look at:
     * [CodeUnusable] is about what the person typed, [Unverified] about a file this
     * phone did not write, and [UnusableResponse] about an answer the server sent that
     * this gate cannot use at all. All three are [PersonFacing] — the code is spent
     * before the last two can arrive, and the first was never good enough to spend — so
     * the sentence has to say what happened and that nothing was changed.
     *
     * One seal means a caller can catch "any restore refusal" without listing the types,
     * and adding a fourth state is a visible change here rather than a new exception
     * type scattered through the gate.
     */
    sealed class RestoreFailure(
        message: String,
        cause: Throwable? = null,
    ) : Exception(message, cause),
        PersonFacing

    /**
     * The typed code cannot be one, and [message] already says so in the words to show.
     *
     * [PersonFacing] because by the time a restore reaches the screen the person is
     * standing in front of it with a code in her hand: "the backup wasn't restored" would
     * replace a sentence that says which part of the code to look at with one that says
     * nothing, and there is no action in it.
     */
    class CodeUnusable(
        message: String,
    ) : RestoreFailure(message)

    /**
     * The server released a key without recognising the file it is for.
     *
     * [PersonFacing] for the same reason as [CodeUnusable] is: by the time this is
     * thrown the code has been spent, so the sentence has to say both what went wrong
     * and that nothing was changed.
     */
    class Unverified(
        message: String,
    ) : RestoreFailure(message)

    /**
     * The server answered a shape this gate cannot act on: no device, household or key
     * to bind the authorisation to.
     *
     * This is not the person's fault and it is not a code problem — the code was spent
     * before the answer arrived, and nothing is applied until all three are present —
     * so the sentence says what was missing and that nothing changed. It replaces the
     * previous `error(...)`, which escaped as an `IllegalStateException`: an internal
     * error surfacing as a refusal, with no sentence and no statement about what was
     * touched.
     */
    class UnusableResponse(
        message: String,
        cause: Throwable? = null,
    ) : RestoreFailure(message, cause)

    /**
     * @param sha256 hex digest of the file about to be restored. Naming it is what
     *        stops a doctored or borrowed file: the server checks it against this
     *        device's own record before releasing the key.
     * @return the authorisation, or a failure carrying the server's reason.
     */
    fun consume(
        rawCode: String,
        sha256: String?,
    ): Result<Authorization> =
        consumeWith(
            rawCode = rawCode,
            sha256 = sha256,
            signIn = api::signInAnonymously,
            restore = api::restoreSession,
            rpc = api::rpc,
            parse = { result -> parse(result) },
        )

    /**
     * The steps [consume] takes, as parameters so a test can drive each failure mode
     * without a socket; the public method is the only production caller.
     *
     * Every failure the steps can produce comes back as a [Result]: a refusal is a
     * [RestoreFailure], a transport error an [ApiException], and an unexpected exception
     * is still returned rather than thrown so the screen can fall back to the import
     * table's sentence. Cancellation is the one exception — it propagates, because a
     * cancelled restore is not a verdict about the code.
     *
     * The catch-all is deliberate: the API layer can fail in any way, and every failure
     * is a result the caller can show a sentence for. Naming each possible type here
     * would be a list that drifts from what the transport actually throws.
     */
    @Suppress("TooGenericExceptionCaught")
    internal fun consumeWith(
        rawCode: String,
        sha256: String?,
        signIn: () -> Session,
        restore: (Session) -> Unit,
        rpc: (String, JsonObject) -> JsonObject,
        parse: (JsonObject) -> Authorization,
    ): Result<Authorization> =
        try {
            // One normalisation for both codes. A parent reads a pairing code and a
            // restore code off the same kind of screen, and this phone's keyboard adds
            // the same spaces, dashes and capitals to each.
            val code = normalize(rawCode)
            // Refused here rather than by the server: a code of the wrong length cannot
            // match anything, so naming it locally saves a round trip and — the part that
            // matters — tells the person the code is short instead of that it is unknown.
            if (code.length != RESTORE_CODE_LENGTH) {
                throw CodeUnusable(
                    "A restore code is $RESTORE_CODE_LENGTH characters and is read off the " +
                        "portal. Check it against the screen and try again.",
                )
            }

            // A freshly installed app has no identity — that is why it is restoring. An
            // anonymous session is created solely to have an auth.uid() to record against,
            // and it is discarded as soon as the call returns.
            val session = signIn()
            restore(session)

            val result =
                rpc(
                    "rpc_consume_restore_code_v1",
                    buildJsonObject {
                        put("p_code", code)
                        sha256?.let { put("p_sha256", it) }
                    },
                )

            Result.success(parse(result))
        } catch (cancellation: CancellationException) {
            // Not a refusal of the restore: the caller went away (the screen closed, the
            // flow was replaced). Turning it into a failure would put a sentence about a
            // code in front of someone whose screen is gone, and rethrowing keeps the
            // cancellation visible to structured concurrency instead of being reported
            // as a verdict about the code.
            throw cancellation
        } catch (failure: Exception) {
            Result.failure(failure)
        }

    companion object {
        /**
         * `rpc_create_restore_code_v1` draws ten characters from one alphabet, so a code
         * of any other length is one the server has never issued.
         */
        const val RESTORE_CODE_LENGTH = 10

        /** Same normalisation as a pairing code: people type spaces, dashes, lowercase. */
        fun normalize(raw: String): String = PairingCode.normalize(raw)

        /**
         * Reads a non-blank string from the server's answer, or refuses the whole answer.
         *
         * Each of the three fields gets a different sentence because each names a
         * different thing missing, but the shape is one: a field that is absent or blank
         * leaves no authorisation to hand on, so the answer is unusable rather than
         * partially usable.
         */
        private fun requiredText(
            result: JsonObject,
            field: String,
            missing: String,
        ): String =
            result[field]
                ?.jsonPrimitive
                ?.contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?: throw UnusableResponse(
                    "The server answered the restore without saying $missing. " +
                        "Ask a parent for a new code — nothing on this phone was changed.",
                )

        /**
         * Decodes the released key, or refuses the answer when it is not readable.
         *
         * This is the one step that can fail after every field was present, and it fails
         * the same way: there is no authorisation to hand on and nothing has been
         * decrypted.
         */
        private fun decodeKeyOrRefuse(
            key: String,
            decodeKey: (String) -> ByteArray,
        ): ByteArray =
            try {
                decodeKey(key)
            } catch (e: IllegalArgumentException) {
                throw UnusableResponse(
                    "The server sent a backup key this phone could not read. " +
                        "Ask a parent for a new code — nothing on this phone was changed.",
                    cause = e,
                )
            }

        /**
         * The server's answer to a spent code, checked before it becomes an [Authorization].
         *
         * Separate from [consume] because the rule that matters here is a decision about a
         * document, and the Keystore half of [consume] cannot run on the JVM: this is the half
         * a test can hold to. [decodeKey] is a seam for the same reason as
         * [DeviceKeyVault.Aead] — `android.util.Base64` is a stub under the JVM gate, so a
         * test supplies the JDK decoder while production keeps the Android one.
         *
         * `backup_verified` is the server's answer to "is this file one this device wrote".
         * It arrives with the key, so this is the last place that can refuse before anything
         * is decrypted or applied with it (R12-A2-03). The default is false, not true: a
         * server that stops sending the field must fail closed.
         *
         * @throws Unverified when the server released the key without recognising the file.
         * @throws UnusableResponse when the answer is missing a field or carries an
         *   unreadable key, so there is no authorisation to hand on.
         */
        internal fun parse(
            result: JsonObject,
            decodeKey: (String) -> ByteArray = { key ->
                android.util.Base64.decode(key, android.util.Base64.NO_WRAP)
            },
        ): Authorization {
            val deviceId = requiredText(result, "device_id", "which device this restore is for")
            val familyId = requiredText(result, "family_id", "which household it belongs to")
            val key = requiredText(result, "backup_key", "that a backup key was released for this restore")

            val verified = result["backup_verified"]?.jsonPrimitive?.contentOrNull?.toBoolean() ?: false
            if (!verified) {
                throw Unverified(
                    "The server doesn't recognise this file as one this phone wrote, so " +
                        "nothing was restored. Nothing on this phone was changed.",
                )
            }

            val backupKey = decodeKeyOrRefuse(key, decodeKey)

            return Authorization(
                deviceId = deviceId,
                familyId = familyId,
                backupKey = backupKey,
                backupVerified = true,
            )
        }
    }
}
