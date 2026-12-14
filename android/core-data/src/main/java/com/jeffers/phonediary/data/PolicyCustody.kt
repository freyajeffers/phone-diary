package com.jeffers.phonediary.data

import com.jeffers.phonediary.security.ParentCosignature
import com.jeffers.phonediary.security.PinnedParentKey
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The `device_owner.split_custody` block a signed policy may carry (W12-02C).
 *
 * `contracts/policy.schema.json` states the shape (KB-W12-02D); this is the reader the phone
 * uses, and it is deliberately strict in one direction: a block this build cannot read is a
 * refusal, never an invitation to ignore custody. A policy that names a key with a scheme this
 * build does not verify is refused for the same reason — silently dropping the unknown key
 * would leave the household latched against a key the phone cannot check.
 *
 * [PolicyCustody.latched] is one-way on the device as it is in Postgres. A body that says
 * `false` after the phone has latched is an attempt to switch custody off, and
 * [SplitCustodyStore.commit] refuses it regardless of who signed it.
 */
data class PolicyCustody(
    val latched: Boolean,
    val keys: List<PinnedParentKey>,
)

/** What a policy body said about custody: nothing, a readable block, or a refusal. */
sealed interface CustodyBlock {
    /** The body says nothing about custody; the phone keeps whatever it already pinned. */
    data object Absent : CustodyBlock

    data class Present(
        val custody: PolicyCustody,
    ) : CustodyBlock

    /** The body carries a custody block this build will not act on. */
    data class Invalid(
        val reason: String,
    ) : CustodyBlock
}

/** Reads the custody block and the parent co-signature object out of signed JSON. */
object CustodyJson {
    const val KEY = "split_custody"
    const val INVALID_BLOCK: String = "custody_block_invalid"
    const val KEYS_MISSING: String = "custody_keys_missing"
    const val KEYS_INVALID: String = "custody_keys_invalid"

    /** The block inside `device_owner`, at the root or under `rules` (both shapes exist). */
    fun fromBody(body: String): CustodyBlock {
        val root =
            runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
                ?: return CustodyBlock.Absent
        val owner =
            root["device_owner"] as? JsonObject
                ?: (root["rules"] as? JsonObject)?.get("device_owner") as? JsonObject
                ?: return CustodyBlock.Absent
        val block = owner[KEY] as? JsonObject ?: return CustodyBlock.Absent
        return fromObject(block)
    }

    /** The `parent_cosignature` object `sign-policy` returned, or null when there is none. */
    fun cosignature(raw: JsonObject?): ParentCosignature? {
        if (raw == null) return null
        val keyId = raw["parent_key_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val scheme = raw["scheme"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val signature = raw["signature_b64"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (keyId.isBlank() || scheme.isBlank() || signature.isBlank()) return null
        return ParentCosignature(
            parentKeyId = keyId,
            scheme = scheme,
            signatureB64 = signature,
            authenticatorDataB64Url = raw["authenticator_data_b64url"]?.jsonPrimitive?.contentOrNull,
            clientDataJsonB64Url = raw["client_data_json_b64url"]?.jsonPrimitive?.contentOrNull,
            challengeB64Url = raw["challenge_b64url"]?.jsonPrimitive?.contentOrNull,
        )
    }

    private fun fromObject(block: JsonObject): CustodyBlock {
        val rawKeys = block["parent_keys"]
        if (rawKeys != null && rawKeys !is JsonArray) return CustodyBlock.Invalid(KEYS_INVALID)
        val parsed = mutableListOf<PinnedParentKey>()
        for (entry in (rawKeys as? JsonArray).orEmpty()) {
            val objectEntry = entry as? JsonObject ?: return CustodyBlock.Invalid(KEYS_INVALID)
            parsed += key(objectEntry) ?: return CustodyBlock.Invalid(KEYS_INVALID)
        }
        val declared = (block["latched"] as? JsonPrimitive)?.booleanOrNull
        if (block["latched"] != null && declared == null) return CustodyBlock.Invalid(INVALID_BLOCK)
        val latched = declared ?: parsed.isNotEmpty()
        if (latched && parsed.isEmpty()) return CustodyBlock.Invalid(KEYS_MISSING)
        if (!keysValid(parsed)) return CustodyBlock.Invalid(KEYS_INVALID)
        return CustodyBlock.Present(PolicyCustody(latched = latched, keys = parsed))
    }

    private fun key(raw: JsonObject): PinnedParentKey? {
        val id = raw["parent_key_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val scheme = raw["scheme"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val pem = raw["public_key_pem"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val rpId = raw["rp_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (id.isBlank() || scheme !in PinnedParentKey.SCHEMES || !pem.contains("PUBLIC KEY")) return null
        if (scheme == PinnedParentKey.SCHEME_WEBAUTHN_ES256 && rpId.isBlank()) return null
        return PinnedParentKey(parentKeyId = id, scheme = scheme, publicKeyPem = pem, rpId = rpId)
    }

    private fun keysValid(keys: List<PinnedParentKey>): Boolean = keys.map { it.parentKeyId }.toSet().size == keys.size
}
