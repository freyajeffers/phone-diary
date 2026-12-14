package com.jeffers.phonediary.admin

import com.jeffers.phonediary.data.CustodyJson
import com.jeffers.phonediary.data.PolicyEnvelopeV2
import com.jeffers.phonediary.security.ParentCosignVerifier
import com.jeffers.phonediary.security.PinnedParentKey
import com.jeffers.phonediary.security.PolicyEnvelope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant

/**
 * The parent's half of a latched offboarding (W12-02C).
 *
 * The command's payload carries `parent_cosignature` beside the server authorization. The parent
 * signed the prepared canonical object, which is the authorization text itself for v1 and the
 * pre-envelope object for v2 — rebuilt here from the envelope's fields in the exact rendering
 * Postgres produces. The key is looked up in what this phone pinned; a key id from the command
 * is only ever a name, never key material.
 */
internal object ParentUnenrollAuthorization {
    /** One refusal for every parent-signature failure, matching the packet's wording. */
    const val INVALID: String = "invalid_parent_cosignature"

    /** @return null when the command carries a valid parent signature, otherwise [INVALID]. */
    fun refusal(
        command: JsonObject,
        pinnedKey: (String) -> PinnedParentKey?,
    ): String? {
        val payload = command["payload"] as? JsonObject
        val raw = payload?.get("parent_cosignature") as? JsonObject ?: return INVALID
        val cosignature = CustodyJson.cosignature(raw) ?: return INVALID
        val key = pinnedKey(cosignature.parentKeyId) ?: return INVALID
        val document = authorizationDocument(command) ?: return INVALID
        val candidates = candidates(document)
        if (candidates.isEmpty()) return INVALID
        return if (candidates.any { ParentCosignVerifier.verify(cosignature, key, it) == null }) null else INVALID
    }

    /** The exact bytes a parent's signature covers for the authorization's envelope version. */
    private fun candidates(document: JsonObject): List<String> {
        val canonical = document.text("canonical").orEmpty()
        if (envelopeVersionOf(document) == PolicyEnvelopeVersion.V1) {
            return listOf(canonical).filter { it.isNotBlank() }
        }
        val signedPayload = document.text("signed_payload") ?: return emptyList()
        val parsed =
            PolicyEnvelopeV2.parseUnenroll(signedPayload) as? PolicyEnvelopeV2.ParsedUnenroll.Authorization
                ?: return emptyList()
        // A v2 envelope normalises `expires_at` to milliseconds, so the prepared canonical the
        // parent actually signed cannot always be rebuilt from the envelope's fields. When the
        // authorization carries the exact prepared text, that is the one that counts — after
        // proving it names this very command, so a signature made for another cannot be moved.
        val prepared =
            document
                .text("prepared_canonical")
                ?.takeIf { text -> preparedCanonicalBinds(text, parsed.envelope) }
        return listOf(prepared, prepareCanonical(parsed.envelope), canonical)
            .filterNotNull()
            .filter { it.isNotBlank() }
            .distinct()
    }

    /** Whether a prepared canonical names the same command, device, key and instant as the envelope. */
    private fun preparedCanonicalBinds(
        text: String,
        envelope: PolicyEnvelope.Unenroll,
    ): Boolean {
        val signed = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return false
        val matches =
            signed.text("command_id") == envelope.commandId &&
                signed.text("device_id") == envelope.deviceId &&
                signed.text("device_key_fingerprint") == envelope.deviceKeyFingerprint &&
                signed.text("kind") == envelope.kind &&
                signed.text("policy_key_id") == envelope.policyKeyId &&
                signed["policy_revision"]?.jsonPrimitive?.intOrNull == envelope.policyRevision
        if (!matches) return false
        val prepared =
            signed.text("expires_at")?.let { value ->
                runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()
            }
        val published = runCatching { Instant.parse(envelope.expiresAt).toEpochMilli() }.getOrNull()
        return prepared != null && published != null && prepared == published
    }

    /**
     * `rpc_prepare_unenroll_v1`'s canonical object rebuilt from the v2 envelope.
     *
     * Postgres renders `jsonb_build_object(...)::text` with a space after each colon and comma
     * and its keys ordered by length then alphabetically. The runtimes only agree if the bytes
     * agree, so the order is written out rather than left to a JSON serializer.
     */
    private fun prepareCanonical(envelope: PolicyEnvelope.Unenroll): String =
        "{\"kind\": ${PolicyEnvelope.quote(envelope.kind)}, " +
            "\"device_id\": ${PolicyEnvelope.quote(envelope.deviceId)}, " +
            "\"command_id\": ${PolicyEnvelope.quote(envelope.commandId)}, " +
            "\"expires_at\": ${PolicyEnvelope.quote(envelope.expiresAt)}, " +
            "\"policy_key_id\": ${PolicyEnvelope.quote(envelope.policyKeyId)}, " +
            "\"policy_revision\": ${envelope.policyRevision}, " +
            "\"device_key_fingerprint\": ${PolicyEnvelope.quote(envelope.deviceKeyFingerprint)}}"
}

/** The signed authorization inside a command's payload, or null when the command has none. */
private fun authorizationDocument(command: JsonObject): JsonObject? {
    val payload = command["payload"] as? JsonObject
    return payload?.get("authorization") as? JsonObject
}

/** The authorization's envelope version, or null when it names one this build does not know. */
private fun envelopeVersionOf(document: JsonObject): Int? =
    when (document.text("envelope_version")?.toIntOrNull() ?: PolicyEnvelopeVersion.V1) {
        PolicyEnvelopeVersion.V1 -> PolicyEnvelopeVersion.V1
        PolicyEnvelopeVersion.V2 -> PolicyEnvelopeVersion.V2
        else -> null
    }

/** The text of a JSON field, or null when it is absent or is not a primitive. */
private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull
