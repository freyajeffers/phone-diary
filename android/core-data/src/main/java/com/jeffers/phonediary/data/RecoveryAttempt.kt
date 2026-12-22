package com.jeffers.phonediary.data

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * The device-side end of existing-device recovery: what the phone sends, and what it makes
 * of the server's answer.
 *
 * The server contract is docs/specs/device-recovery-rpc-contract.md §3. The consume RPC
 * never raises for an unusable code; it answers an envelope so the refusal can be committed
 * to the family's audit chain, and the envelope's `code` is the stable token to switch on.
 * That switch lives here, not in a screen, because both the onboarding screen and the tests
 * have to read the same answer the same way.
 *
 * Nothing in this path is privileged: the session is this phone's own anonymous device
 * account, the RPC is granted to `authenticated` only, and no service-role credential exists
 * on a device ([PhoneDiaryApi] has none to use).
 */
enum class RecoveryRefusal {
    /** A parent revoked this code, or a newer one replaced it. */
    REVOKED_OR_SUPERSEDED,

    /** The code was already spent by an earlier recovery. */
    CONSUMED,

    /** Past its expiry (codes live 15 minutes by default). */
    EXPIRED,

    /** No code with that hash was ever issued. */
    UNKNOWN_CODE,

    /** The code names a device row that no longer exists, or that moved family. */
    DEVICE_MISSING,

    /**
     * The presented install id belongs to a device in another family, or names more than
     * one device. The server will not adopt a row by install id, and neither will we.
     */
    INSTALL_ID_NOT_THIS_DEVICE,

    /** The device row has no install id to compare against, or a different one. */
    INSTALL_ID_MISMATCH,

    /** This key fingerprint already belongs to another device in the family. */
    KEY_CONFLICT,

    /** This session already owns a different device row. */
    CALLER_ALREADY_BOUND,

    /** The request itself was malformed (an empty code, a name out of range, a short key). */
    INVALID_REQUEST,

    /** This phone's session could not be used for the call. */
    UNAUTHENTICATED,

    /** Anything the contract does not name, or a failure that never reached the server. */
    OTHER,
    ;

    companion object {
        /**
         * Reads one refusal.
         *
         * The contract's stable token is `code` (uppercase, e.g. `CROSS_FAMILY_INSTALL_ID`);
         * `reason` carries the same fact as a lowercase machine token for now. `code` is
         * read first because it is the one the contract promises to keep stable, and a
         * sentence in `reason` must not shadow a known `code`.
         */
        fun from(envelope: JsonObject): RecoveryRefusal {
            val token =
                (
                    envelope["code"]?.jsonPrimitive?.contentOrNull
                        ?: envelope["reason"]?.jsonPrimitive?.contentOrNull
                        ?: ""
                ).uppercase()
            return when (token) {
                "REVOKED" -> REVOKED_OR_SUPERSEDED
                "SUPERSEDED" -> REVOKED_OR_SUPERSEDED
                "CONSUMED" -> CONSUMED
                "EXPIRED" -> EXPIRED
                "UNKNOWN_CODE" -> UNKNOWN_CODE
                "DEVICE_MISSING" -> DEVICE_MISSING
                "INSTALL_ID_MISSING" -> INSTALL_ID_MISMATCH
                "INSTALL_ID_MISMATCH" -> INSTALL_ID_MISMATCH
                "CROSS_FAMILY_INSTALL_ID" -> INSTALL_ID_NOT_THIS_DEVICE
                "AMBIGUOUS_INSTALL_ID" -> INSTALL_ID_NOT_THIS_DEVICE
                "KEY_CONFLICT" -> KEY_CONFLICT
                "CALLER_ALREADY_BOUND" -> CALLER_ALREADY_BOUND
                "VALIDATION_FAILED" -> INVALID_REQUEST
                "INVALID_REQUEST" -> INVALID_REQUEST
                "UNAUTHENTICATED" -> UNAUTHENTICATED
                else -> OTHER
            }
        }
    }
}

/**
 * A recovery the server accepted: the device and family it bound, and the policy the phone
 * already had there.
 *
 * [policyRevision] is the server's `last_policy_revision` for the row, reported for the
 * screen; it is not written over the phone's own stored revision, which records what this
 * phone actually received.
 */
data class RecoveryBinding(
    val deviceId: String,
    val familyId: String,
    val familyName: String,
    val policyState: String = "",
    val policyRevision: Int = 0,
) {
    companion object {
        /** Reads a success envelope, or null when it is not the success shape. */
        fun from(body: JsonObject): RecoveryBinding? {
            if (body["ok"]?.jsonPrimitive?.contentOrNull == "false") return null
            val deviceId = body["device_id"]?.jsonPrimitive?.contentOrNull ?: return null
            val familyId = body["family_id"]?.jsonPrimitive?.contentOrNull ?: return null
            return RecoveryBinding(
                deviceId = deviceId,
                familyId = familyId,
                familyName = body["family_name"]?.jsonPrimitive?.contentOrNull ?: "",
                policyState = body["policy_state"]?.jsonPrimitive?.contentOrNull ?: "",
                policyRevision =
                    body["policy_revision"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0,
            )
        }
    }
}

/**
 * What one consume call produced: a binding, or the refusal the server audited.
 *
 * A sealed result rather than an exception, because a refusal here is an ordinary answer:
 * the server committed it to the audit chain, and the phone has to show it without treating
 * it as a crash. Transport failures are still exceptions, thrown by [PhoneDiaryApi].
 */
sealed interface RecoveryOutcome {
    data class Recovered(
        val binding: RecoveryBinding,
    ) : RecoveryOutcome

    data class Refused(
        val refusal: RecoveryRefusal,
    ) : RecoveryOutcome
}

/**
 * A refusal carried as a failure, for the callers that fold a `Result`.
 *
 * [ErrorText.forRecovery] turns it back into the sentence for [refusal]. It is not an
 * [ApiException]: the server answered normally and the refusal is already audited, so it
 * must not be classified as a transport or session error.
 */
class RecoveryRefused(
    val refusal: RecoveryRefusal,
) : Exception("recovery refused: ${refusal.name}")

/**
 * Consumes [code] for the device this install already belongs to and re-binds the stored
 * record in place.
 *
 * Everything platform-specific is a parameter, so the decision itself is testable on the
 * JVM: the server call, the store, and the key material the caller already produced.
 *
 * Refusals change nothing locally: a server refusal is thrown as [RecoveryRefused], and a
 * server answer that names a different device or family than the stored one is refused
 * rather than written, because adopting it would move this phone's diary under another
 * device's identity.
 *
 * @return the re-bound stored record.
 */
fun recoverExistingDevice(
    api: PhoneDiaryApi,
    store: DeviceStore,
    code: String,
    nickname: String,
    installId: String,
    publicKeyPem: String,
    keyFingerprint: String,
    hardwareKeyAlias: String,
    session: Session,
): Enrollment {
    val previous = store.load()
    val binding =
        when (val outcome = api.consumeDeviceRecovery(code, nickname, publicKeyPem, keyFingerprint, installId)) {
            is RecoveryOutcome.Refused -> throw RecoveryRefused(outcome.refusal)
            is RecoveryOutcome.Recovered -> outcome.binding
        }
    return if (previous == null) {
        // Nothing local to preserve (a wiped or unreadable store): this is the first
        // record for a device the server still knows, so write it whole.
        val enrollment =
            Enrollment(
                deviceId = binding.deviceId,
                familyId = binding.familyId,
                familyName = binding.familyName,
                deviceName = nickname,
                keyFingerprint = keyFingerprint,
                publicKeyPem = publicKeyPem,
                hardwareKeyAlias = hardwareKeyAlias,
                wrappedPrivateKey = "",
                accessToken = session.accessToken,
                refreshToken = session.refreshToken,
                expiresAtEpochSeconds = session.expiresAtEpochSeconds,
            )
        store.savePaired(enrollment)
        enrollment
    } else {
        // The ordinary case: a record already exists, and the server's answer must match
        // it exactly.
        store.applyRecovery(
            deviceId = binding.deviceId,
            familyId = binding.familyId,
            familyName = binding.familyName,
            deviceName = nickname,
            keyFingerprint = keyFingerprint,
            publicKeyPem = publicKeyPem,
            hardwareKeyAlias = hardwareKeyAlias,
            accessToken = session.accessToken,
            refreshToken = session.refreshToken,
            expiresAt = session.expiresAtEpochSeconds,
        ) ?: error("the server's recovery did not match this phone's stored identity")
    }
}
