package com.jeffers.phonediary.backup

import com.jeffers.phonediary.data.PairingCode
import com.jeffers.phonediary.data.PersonFacing
import com.jeffers.phonediary.data.PhoneDiaryApi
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
     * The typed code cannot be one, and [message] already says so in the words to show.
     *
     * [PersonFacing] because by the time a restore reaches the screen the person is
     * standing in front of it with a code in her hand: "the backup wasn't restored" would
     * replace a sentence that says which part of the code to look at with one that says
     * nothing, and there is no action in it.
     */
    class CodeUnusable(
        message: String,
    ) : Exception(message),
        PersonFacing

    /**
     * The server released a key without recognising the file it is for.
     *
     * [PersonFacing] for the same reason as [CodeUnusable] is: by the time this is
     * thrown the code has been spent, so the sentence has to say both what went wrong
     * and that nothing was changed.
     */
    class Unverified(
        message: String,
    ) : Exception(message),
        PersonFacing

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
        runCatching {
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
            val session = api.signInAnonymously()
            api.restoreSession(session)

            val result =
                api.rpc(
                    "rpc_consume_restore_code_v1",
                    buildJsonObject {
                        put("p_code", code)
                        sha256?.let { put("p_sha256", it) }
                    },
                )

            parse(result)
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
         */
        internal fun parse(
            result: JsonObject,
            decodeKey: (String) -> ByteArray = { key ->
                android.util.Base64.decode(key, android.util.Base64.NO_WRAP)
            },
        ): Authorization {
            val deviceId =
                result["device_id"]?.jsonPrimitive?.contentOrNull
                    ?: error("The server did not say which device this restore is for.")

            val key =
                result["backup_key"]?.jsonPrimitive?.contentOrNull
                    ?: error("The server did not release a backup key for this restore.")

            val verified = result["backup_verified"]?.jsonPrimitive?.contentOrNull?.toBoolean() ?: false
            if (!verified) {
                throw Unverified(
                    "The server doesn't recognise this file as one this phone wrote, so " +
                        "nothing was restored. Nothing on this phone was changed.",
                )
            }

            return Authorization(
                deviceId = deviceId,
                familyId = result["family_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                backupKey = decodeKey(key),
                backupVerified = true,
            )
        }
    }
}
