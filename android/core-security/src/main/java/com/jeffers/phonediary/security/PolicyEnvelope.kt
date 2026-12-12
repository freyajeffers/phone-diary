package com.jeffers.phonediary.security

/**
 * The v2 signed envelope: a domain tag in front of a canonical object (R10-05, R9-CR-01).
 *
 * v1 signs the policy body and nothing else. That is enough to prove *a* body was signed by
 * *a* key, and not enough to prove which phone, which family, which revision or which kind of
 * document: a signature over an unenroll canonical object is also a signature over any policy
 * body whose bytes happen to be identical, and a policy for one revision can be replayed as a
 * policy for another because the revision never entered the signed bytes.
 *
 * v2 fixes both with the two cheapest possible measures:
 *
 *  1. **A tag.** `PD_POLICY_V1\0` or `PD_UNENROLL_V1\0` comes first, so the bytes a signature
 *     covers cannot be reinterpreted as another kind of document. The NUL cannot appear inside
 *     JSON, so a tag is unambiguous about where it ends.
 *  2. **A closed envelope.** The signed object names the device, the family, the revision, the
 *     body hash, the key id and the issue time. The device checks every one of them against
 *     what it already holds, so a re-used signature names the wrong device or revision and is
 *     refused without any state.
 *
 * The canonical form is RFC 8785 (JCS) with sorted keys and no whitespace, because Postgres,
 * Deno, Node and Kotlin all have to produce the same bytes from the same object. The envelope
 * has a closed, small schema — all strings and one integer — so this file implements the part
 * of JCS that schema needs and refuses anything else rather than guessing.
 */
object PolicyEnvelope {
    const val POLICY_DOMAIN: String = "PD_POLICY_V1\u0000"
    const val UNENROLL_DOMAIN: String = "PD_UNENROLL_V1\u0000"

    /** The only version this file builds. v1 has no envelope at all. */
    const val VERSION: Int = 2

    /**
     * The v2 policy envelope.
     *
     * The body is not carried: its SHA-256 is, over the exact bytes the phone receives. Binding
     * the hash binds the body without sending it twice, and the phone recomputes the hash from
     * the policy it is about to apply — so a body swapped in transit fails before anything is
     * stored.
     */
    data class Policy(
        val deviceId: String,
        val familyId: String,
        val policyVersion: Int,
        val bodySha256: String,
        val issuedAt: String,
        val signingKeyId: String,
    ) {
        /** The canonical object, keys in JCS order, exactly as the server emits it. */
        fun canonical(): String =
            "{" +
                "\"body_sha256\":${quote(bodySha256)}," +
                "\"device_id\":${quote(deviceId)}," +
                "\"envelope_version\":$VERSION," +
                "\"family_id\":${quote(familyId)}," +
                "\"issued_at\":${quote(issuedAt)}," +
                "\"policy_version\":$policyVersion," +
                "\"signing_key_id\":${quote(signingKeyId)}" +
                "}"

        /** The tag and the canonical object: what the signature covers. */
        fun signedText(): String = POLICY_DOMAIN + canonical()
    }

    /**
     * The v2 offboarding envelope.
     *
     * Every field the v1 canonical object carries is still here — the queue RPC re-checks them
     * against live state — plus the family and the version, so the tag is not the only thing
     * separating an offboarding signature from a policy one.
     */
    data class Unenroll(
        val commandId: String,
        val deviceId: String,
        val deviceKeyFingerprint: String,
        val expiresAt: String,
        val familyId: String,
        val kind: String,
        val policyKeyId: String,
        val policyRevision: Int,
    ) {
        fun canonical(): String =
            "{" +
                "\"command_id\":${quote(commandId)}," +
                "\"device_id\":${quote(deviceId)}," +
                "\"device_key_fingerprint\":${quote(deviceKeyFingerprint)}," +
                "\"envelope_version\":$VERSION," +
                "\"expires_at\":${quote(expiresAt)}," +
                "\"family_id\":${quote(familyId)}," +
                "\"kind\":${quote(kind)}," +
                "\"policy_key_id\":${quote(policyKeyId)}," +
                "\"policy_revision\":$policyRevision" +
                "}"

        fun signedText(): String = UNENROLL_DOMAIN + canonical()
    }

    /**
     * The tag a signed payload begins with, or null when it begins with no tag at all.
     *
     * Read from the bytes rather than from a JSON field, because the tag has to be part of what
     * was signed: a caller that could name its own domain would be choosing which vocabulary
     * its signature belongs to.
     */
    fun domainOf(signed: ByteArray): String? =
        DOMAINS.firstOrNull { domain -> domain.toByteArray(Charsets.UTF_8).let { signed.startsWith(it) } }

    /** The payload after the tag, as text — the part a canonical-form check compares. */
    fun bodyOf(signed: ByteArray): String? =
        domainOf(signed)?.let { domain ->
            val tag = domain.toByteArray()
            String(signed, tag.size, signed.size - tag.size)
        }

    /**
     * A JSON string literal in RFC 8785 form.
     *
     * Only what the schema can produce is handled exactly as JCS mandates: the two mandatory
     * escapes, the five two-character control escapes, and `\u00xx` for the rest of C0. Every
     * field here is a UUID, a hex digest, an RFC 3339 instant or a lower_snake kind, so this is
     * a formality — but a formality that must be identical on four runtimes, which is why it is
     * written out rather than borrowed from a serializer whose defaults are free to change.
     */
    fun quote(value: String): String =
        buildString {
            append('"')
            value.forEach { character ->
                when (character) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\b' -> append("\\b")
                    '\u000C' -> append("\\f")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else ->
                        if (character < '\u0020') {
                            val high = HEX[(character.code shr 4) and 0xF]
                            val low = HEX[character.code and 0xF]
                            append("\\u00").append(high).append(low)
                        } else {
                            append(character)
                        }
                }
            }
            append('"')
        }

    private val DOMAINS = listOf(POLICY_DOMAIN, UNENROLL_DOMAIN)
    private const val HEX = "0123456789abcdef"

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
        size >= prefix.size && prefix.indices.all { index -> this[index] == prefix[index] }
}
