package com.jeffers.phonediary.data

import com.jeffers.phonediary.security.PolicyEnvelope
import com.jeffers.phonediary.security.PolicyEnvelopeCheck
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.util.Base64

/**
 * A command is a signed document, and it is the only document that can spend a child's day
 * (R8-01).
 *
 * A policy is signed and the phone verifies it. A command was not: a row in `commands` said
 * "grant 900 minutes" or "reset this device", the phone did it, and nothing in the chain tied
 * the row to the parents. That made the whole signed-policy design narrower than it looked —
 * whoever could write a command row could grant unlimited screen time or wipe the phone, and
 * the signature on the policy would still verify.
 *
 * The fix is the same shape as the policy envelope: a domain tag (`PD_CMD_V1|<kind>\0`) in front
 * of a canonical object that binds the command id, the device, the kind, the expiry and the
 * payload hash, signed with the family's policy key. The tag carries the *kind*, so a signature
 * for a pause can never be replayed as a bonus grant.
 *
 * What is deliberately *not* here yet: the 2-of-2 co-signature for `reset_device` and the Rekor
 * anchor. Both need the parent key registry (`W12-02B`/`C`), and pretending otherwise would be a
 * comment rather than a control.
 */
object CommandEnvelope {
    const val DOMAIN_PREFIX: String = "PD_CMD_V1|"

    /** The kinds this build can verify, matching the closed set the database accepts. */
    val KINDS: Set<String> =
        setOf(
            "pause",
            "resume",
            "bonus_time",
            "data_request",
            "deletion",
            "policy_refresh",
            "reset_device",
            "check_update",
            "unenroll_device_owner",
            "day_override",
            // The safety kinds (R9-SM-01, R9-CR-03, R10-ADV8-04). Listed here so a signature over
            // `PD_CMD_V1|emergency_stop_collection` verifies as its own document: the tag carries
            // the kind, so a stop cannot be replayed as a pause or as a wipe.
            "emergency_stop_collection",
            "resume_collection",
            "remote_lock",
            "remote_wipe",
        )

    private val KEYS =
        setOf(
            "command_id",
            "device_id",
            "envelope_version",
            "expires_at",
            "issued_at",
            "kind",
            "nonce",
            "payload_sha256",
            "signing_key_id",
        )

    /** `PD_CMD_V1|<kind>\0` — the tag a command signature must begin with. */
    fun domain(kind: String): String? = kind.lowercase().takeIf { it in KINDS }?.let { "$DOMAIN_PREFIX$it\u0000" }

    /**
     * The v2 command envelope, canonicalised in JCS order.
     *
     * `payload_sha256` binds the effects — the minutes, the package — without the device having
     * to trust an unsigned field: the payload it is about to apply is hashed and compared.
     */
    data class Fields(
        val commandId: String,
        val deviceId: String,
        val kind: String,
        val nonce: String,
        val expiresAt: String,
        val issuedAt: String,
        val payloadSha256: String,
        val signingKeyId: String,
    ) {
        fun canonical(): String =
            "{" +
                "\"command_id\":${PolicyEnvelope.quote(commandId)}," +
                "\"device_id\":${PolicyEnvelope.quote(deviceId)}," +
                "\"envelope_version\":2," +
                "\"expires_at\":${PolicyEnvelope.quote(expiresAt)}," +
                "\"issued_at\":${PolicyEnvelope.quote(issuedAt)}," +
                "\"kind\":${PolicyEnvelope.quote(kind)}," +
                "\"nonce\":${PolicyEnvelope.quote(nonce)}," +
                "\"payload_sha256\":${PolicyEnvelope.quote(payloadSha256)}," +
                "\"signing_key_id\":${PolicyEnvelope.quote(signingKeyId)}" +
                "}"
    }

    sealed interface Verification {
        data object Verified : Verification

        data class Refused(
            val reason: String,
        ) : Verification

        /**
         * The command arrived with no signature at all.
         *
         * Distinct from a refusal because the caller decides what to do about it: the phone
         * refuses these outright once a family has latched custody, and until then the other
         * controls (the daily cap, the replay ledger) are what stand between an unsigned row
         * and the child's day.
         */
        data object Unsigned : Verification
    }

    /**
     * Checks a command's authorization against the key this phone pinned.
     *
     * @param authorization the `authorization` object inside the command's payload.
     * @param expected what the command row itself says, so the envelope is compared to the
     *   command rather than to itself.
     */
    @Suppress("ReturnCount") // one named refusal per check, which is the point of the codes
    fun verify(
        authorization: JsonObject?,
        expected: Fields,
        pinnedKeyPem: String,
        sha256: (ByteArray) -> String,
    ): Verification {
        if (authorization == null) return Verification.Unsigned
        val version = authorization["envelope_version"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
        if (version != 2) return Verification.Refused("command_envelope_version_unsupported")
        val signedPayload =
            authorization["signed_payload"]?.jsonPrimitive?.contentOrNull
                ?: return Verification.Refused("command_signed_payload_missing")
        val signature =
            authorization["signature"]?.jsonPrimitive?.contentOrNull
                ?: return Verification.Refused("command_signature_missing")

        val bytes =
            runCatching { Base64.getDecoder().decode(signedPayload) }
                .getOrElse { return Verification.Refused("command_signed_payload_not_base64") }
        val tag = domain(expected.kind) ?: return Verification.Refused("command_kind_unknown")
        val tagBytes = tag.toByteArray()
        if (bytes.size <= tagBytes.size || !tagBytes.indices.all { bytes[it] == tagBytes[it] }) {
            return Verification.Refused("command_domain_mismatch")
        }
        val body = String(bytes, tagBytes.size, bytes.size - tagBytes.size)
        val parsed =
            runCatching { Json.parseToJsonElement(body) as? JsonObject }
                .getOrNull()
                ?: return Verification.Refused("command_envelope_unreadable")
        if (parsed.keys != KEYS) return Verification.Refused("command_envelope_unknown_fields")
        val fields =
            Fields(
                commandId = parsed["command_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                deviceId = parsed["device_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                kind = parsed["kind"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                nonce = parsed["nonce"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                expiresAt = parsed["expires_at"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                issuedAt = parsed["issued_at"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                payloadSha256 = parsed["payload_sha256"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                signingKeyId = parsed["signing_key_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            )
        if (fields.canonical() != body) return Verification.Refused("command_envelope_not_canonical")
        if (parsed["envelope_version"]?.jsonPrimitive?.intOrNull != 2) {
            return Verification.Refused("command_envelope_version_unsupported")
        }
        // Every field of the envelope has to match the command being applied, or the signature
        // is over a different command than the one in hand.
        if (!bound(fields, expected)) return Verification.Refused("command_not_bound")
        val failure = PolicyEnvelopeCheck.checkSignature(pinnedKeyPem, bytes, signature)
        return if (failure == null) Verification.Verified else Verification.Refused(failure)
    }

    /** Every field of the envelope, compared to the command row it is meant to authorise. */
    private fun bound(
        fields: Fields,
        expected: Fields,
    ): Boolean =
        listOf(
            fields.commandId to expected.commandId,
            fields.deviceId to expected.deviceId,
            fields.kind to expected.kind.lowercase(),
            fields.nonce to expected.nonce,
            fields.expiresAt to expected.expiresAt,
            fields.payloadSha256 to expected.payloadSha256,
            fields.signingKeyId to expected.signingKeyId,
        ).all { (signed, row) -> signed == row }

    /** The hash of the payload a command carries, in the same form the signer used. */
    fun payloadSha256(
        payload: JsonObject?,
        sha256: (ByteArray) -> String,
    ): String = sha256((payload?.toString() ?: "{}").toByteArray())
}
