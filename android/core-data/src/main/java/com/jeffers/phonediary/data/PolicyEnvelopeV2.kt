package com.jeffers.phonediary.data

import com.jeffers.phonediary.security.PolicyEnvelope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.util.Base64

/**
 * Reading the v2 envelopes off the wire (R10-05).
 *
 * [PolicyEnvelope] builds the bytes a signature covers; this reads them back and refuses
 * anything that is not exactly the canonical form. The two halves are split along the module
 * boundary on purpose: `:core-security` holds no JSON parser (it is the module that must be
 * reasoned about without one), so the parsing lives here beside the rest of the wire types.
 *
 * The canonical-form check is the part worth reading twice. The envelope is signed as
 * `tag + canonical(object)`, and a verifier that reconstructed the object from its parsed
 * fields *before* checking the signature would only ever verify its own reconstruction — a
 * server that signed `{"policy_version": 3}` with keys in a different order, or with a
 * duplicate key, or with a trailing space, would pass. So the parsed fields are re-canonicalised
 * and compared to the bytes that arrived, and only then is the signature checked. Whatever was
 * signed is what was verified.
 */
object PolicyEnvelopeV2 {
    private val POLICY_KEYS =
        setOf(
            "body_sha256",
            "device_id",
            "envelope_version",
            "family_id",
            "issued_at",
            "policy_version",
            "signing_key_id",
        )

    /** Envelope v2 is the only version with a tag; v1 signs the body text directly. */
    const val VERSION: Int = PolicyEnvelope.VERSION

    sealed interface Parsed {
        data class Policy(
            val envelope: PolicyEnvelope.Policy,
            /** The exact bytes the signature covers, tag included. */
            val signedBytes: ByteArray,
        ) : Parsed

        data class Invalid(
            val reason: String,
        ) : Parsed
    }

    sealed interface ParsedUnenroll {
        data class Authorization(
            val envelope: PolicyEnvelope.Unenroll,
            val signedBytes: ByteArray,
        ) : ParsedUnenroll

        data class Invalid(
            val reason: String,
        ) : ParsedUnenroll
    }

    /** @param signedPayloadBase64 what `rpc_fetch_policy_v1` returns as `signed_payload`. */
    fun parsePolicy(signedPayloadBase64: String): Parsed {
        val parsed =
            payload(signedPayloadBase64, PolicyEnvelope.POLICY_DOMAIN)
                ?: return Parsed.Invalid(REASON)
        val (body, bytes) = parsed
        val fields = fields(body, POLICY_KEYS) ?: return Parsed.Invalid("envelope_unknown_or_missing_fields")
        val version = fields["envelope_version"]?.intOrNull
        if (version != VERSION) return Parsed.Invalid("envelope_version_unsupported")
        val policyVersion =
            fields["policy_version"]?.intOrNull ?: return Parsed.Invalid("envelope_policy_version_invalid")
        val envelope =
            PolicyEnvelope.Policy(
                deviceId = fields["device_id"]?.contentOrNull.orEmpty(),
                familyId = fields["family_id"]?.contentOrNull.orEmpty(),
                policyVersion = policyVersion,
                bodySha256 = fields["body_sha256"]?.contentOrNull.orEmpty(),
                issuedAt = fields["issued_at"]?.contentOrNull.orEmpty(),
                signingKeyId = fields["signing_key_id"]?.contentOrNull.orEmpty(),
            )
        if (envelope.canonical() != body) return Parsed.Invalid("envelope_not_canonical")
        return Parsed.Policy(envelope, bytes)
    }

    /** @param signedPayloadBase64 the `signed_payload` of an offboarding authorization. */
    fun parseUnenroll(signedPayloadBase64: String): ParsedUnenroll {
        val parsed =
            payload(signedPayloadBase64, PolicyEnvelope.UNENROLL_DOMAIN)
                ?: return ParsedUnenroll.Invalid(REASON)
        val (body, bytes) = parsed
        val fields = fields(body, UNENROLL_KEYS) ?: return ParsedUnenroll.Invalid("envelope_unknown_or_missing_fields")
        if (fields["envelope_version"]?.intOrNull != VERSION) {
            return ParsedUnenroll.Invalid("envelope_version_unsupported")
        }
        val revision =
            fields["policy_revision"]?.intOrNull ?: return ParsedUnenroll.Invalid("envelope_revision_invalid")
        val envelope =
            PolicyEnvelope.Unenroll(
                commandId = fields["command_id"]?.contentOrNull.orEmpty(),
                deviceId = fields["device_id"]?.contentOrNull.orEmpty(),
                deviceKeyFingerprint = fields["device_key_fingerprint"]?.contentOrNull.orEmpty(),
                expiresAt = fields["expires_at"]?.contentOrNull.orEmpty(),
                familyId = fields["family_id"]?.contentOrNull.orEmpty(),
                kind = fields["kind"]?.contentOrNull.orEmpty(),
                policyKeyId = fields["policy_key_id"]?.contentOrNull.orEmpty(),
                policyRevision = revision,
            )
        if (envelope.canonical() != body) return ParsedUnenroll.Invalid("envelope_not_canonical")
        return ParsedUnenroll.Authorization(envelope, bytes)
    }

    /** The tag, then the canonical body, then the same body re-derived from its fields. */
    private fun payload(
        signedPayloadBase64: String,
        expectedDomain: String,
    ): Pair<String, ByteArray>? {
        val bytes = runCatching { Base64.getDecoder().decode(signedPayloadBase64) }.getOrNull() ?: return null
        if (PolicyEnvelope.domainOf(bytes) != expectedDomain) return null
        val body = PolicyEnvelope.bodyOf(bytes) ?: return null
        return body to bytes
    }

    /** A closed schema: an envelope with a field this build does not know is not one it can check. */
    private fun fields(
        body: String,
        keys: Set<String>,
    ): Map<String, JsonPrimitive>? {
        val element = runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject ?: return null
        if (element.keys != keys) return null
        return element.mapValues { (_, value) -> value.jsonPrimitive }
    }

    private val UNENROLL_KEYS =
        setOf(
            "command_id",
            "device_id",
            "device_key_fingerprint",
            "envelope_version",
            "expires_at",
            "family_id",
            "kind",
            "policy_key_id",
            "policy_revision",
        )

    /** The one reason that covers every refusal that happens before a field is read. */
    private const val REASON = "signed_payload_unreadable"
}
