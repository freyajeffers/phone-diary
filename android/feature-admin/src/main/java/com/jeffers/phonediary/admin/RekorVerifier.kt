package com.jeffers.phonediary.admin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest
import java.util.Base64

/**
 * Offline verification of a Sigstore Rekor entry (R9-CR-03, R10-03).
 *
 * A parent's remote action — a lock, a wipe — is the most destructive thing this app can do on
 * somebody's behalf, so the phone does not take the server's word that a parent asked for it. It
 * wants a statement that a *transparency log* published, because a log entry cannot be produced
 * retroactively by whoever controls the server.
 *
 * The previous shape of this code was the audit's complaint, and all three parts mattered:
 *
 * - the verification key arrived as a **parameter**, so a caller could pass its own key and sign
 *   its own proof. The key and log id are compiled in here ([SPKI_DER_BASE64], [LOG_ID_HEX]) and
 *   [logIdMatchesSpki] proves the two constants agree with each other;
 * - the signature was checked by searching for a base64 substring, which is a search rather than
 *   a signature check. The SET is parsed, re-canonicalised and verified with ECDSA over the exact
 *   signed bytes by [RekorSet];
 * - there was no *inclusion* proof at all. A signed SET says "the log signed this"; the RFC 6962
 *   audit path says "and it is in the tree the log publishes", which is what makes the entry
 *   checkable by anyone later.
 *
 * The entry is bound to the action by the hashedrekord it contains: the device computes the
 * digest of `REMOTE_WIPE_ISSUED|<deviceId>|<commandId>` and requires the logged record to be that
 * digest. A proof for somebody else's wipe does not verify here.
 */
@Suppress("TooManyFunctions") // one named check per refusal code
object RekorVerifier {
    /**
     * The Sigstore Public Good instance's Rekor key: an ECDSA P-256 SPKI (DER), and the SHA-256 of
     * exactly those bytes as the log id — the same derivation the log uses to name itself.
     */
    const val SPKI_DER_BASE64: String =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE2G2Y+2tabdTV5BcGiBIx0a9fAFwrkBbmLSGtks4L3qX6yYY0zufBnhC8Ur" +
            "/iy55GhWP/9A/bY2LhC30M9+RYtw=="

    const val LOG_ID_HEX: String = "c0d23d6ad406973f9559f3ba2d1ca01f84147d8ffc5b8445c224f98b9591801d"

    /** How old a log entry may be for a remote action to be accepted. */
    const val MAX_ENTRY_AGE_SECONDS: Long = 3600L

    /** Entries cannot be in the future; a small allowance covers a skewed phone clock. */
    const val MAX_FUTURE_SKEW_SECONDS: Long = 300L

    const val WIPE_SUBJECT_PREFIX: String = "REMOTE_WIPE_ISSUED"
    const val STOP_SUBJECT_PREFIX: String = "REMOTE_STOP_ISSUED"

    private val json = Json { ignoreUnknownKeys = false }

    /**
     * The two constants that name a log, kept together so they cannot be paired up wrongly.
     *
     * A log id is the SHA-256 of the log's public key, so a key and an id that do not hash to each
     * other describe no log at all. [agrees] is that arithmetic, and every verification path runs
     * it before it trusts either half.
     */
    data class Pin(
        val spkiDerBase64: String,
        val logIdHex: String,
    ) {
        fun agrees(): Boolean =
            runCatching {
                hex(sha256(Base64.getDecoder().decode(spkiDerBase64))) == logIdHex.lowercase()
            }.getOrDefault(false)
    }

    /** The only pin the phone itself ever verifies against: the log compiled into the app. */
    val PINNED: Pin = Pin(SPKI_DER_BASE64, LOG_ID_HEX)

    /** One entry as the server hands it to the phone. */
    data class Proof(
        val logIdHex: String,
        val logIndex: Long,
        val treeSize: Long,
        val integratedTime: Long,
        val bodyBase64: String,
        val setPayload: ByteArray,
        val setSignatureBase64: String,
        val inclusionHashesHex: List<String>,
        val rootHashHex: String,
    )

    /**
     * The digest a wipe's log entry must carry, so a proof cannot be lifted from another action.
     */
    fun wipeSubjectDigest(
        deviceId: String,
        commandId: String,
    ): String =
        hex(
            sha256("$WIPE_SUBJECT_PREFIX|$deviceId|$commandId".toByteArray(Charsets.UTF_8)),
        )

    /** The same binding for a stop, so a wipe proof cannot be replayed as a stop. */
    fun stopSubjectDigest(
        deviceId: String,
        commandId: String,
    ): String =
        hex(
            sha256("$STOP_SUBJECT_PREFIX|$deviceId|$commandId".toByteArray(Charsets.UTF_8)),
        )

    /** The pinned constants agree with each other: the log id is the hash of the key. */
    fun logIdMatchesSpki(): Boolean = PINNED.agrees()

    /**
     * Verifies the whole chain for one expected subject digest, against the compiled-in log.
     *
     * There is deliberately no way to pass a key in: the audit's finding was that the key arrived
     * as a parameter, so a caller could verify its own proof. Tests that need a fixture key call
     * [refusalAgainstFixturePin], which production sources are forbidden to use (see
     * `RekorPinContractTest`).
     *
     * @return null when the proof verifies, or the name of the first failed check.
     */
    fun refusal(
        proof: Proof,
        expectedSubjectDigest: String,
        nowEpochSeconds: Long,
    ): String? = refusalAgainstFixturePin(proof, expectedSubjectDigest, nowEpochSeconds, PINNED)

    /**
     * The same verification against a [pin] that is not the compiled-in one: a test seam only.
     *
     * A fixture has to be signed by a key whose private half the test holds, which cannot be
     * Sigstore's. Everything else is the real code path, which is why the fixture vectors are
     * worth anything — but a production caller using this would be trusting a key it supplied,
     * so no production source may name it.
     *
     * It is `public` rather than `internal` because the tests that need it live in `:app`, and
     * Kotlin's `internal` does not cross a module boundary. The boundary that matters is enforced
     * instead by `RekorPinContractTest`, which reads every production source and fails if a file
     * other than this one names it.
     */
    @Suppress("ReturnCount") // one named refusal per check, which is the point of the codes
    fun refusalAgainstFixturePin(
        proof: Proof,
        expectedSubjectDigest: String,
        nowEpochSeconds: Long,
        pin: Pin,
    ): String? {
        if (!pin.agrees()) return "rekor_pin_inconsistent"
        if (!proof.logIdHex.equals(pin.logIdHex, ignoreCase = true)) return "rekor_log_id_not_pinned"
        if (!freshness(proof.integratedTime, nowEpochSeconds)) return "rekor_entry_not_fresh"
        val body = bodyBytes(proof.bodyBase64) ?: return "rekor_body_not_base64"
        RekorSet.verdict(proof, body, pin.spkiDerBase64)?.let { return it }
        if (!recordedDigest(body)?.equals(expectedSubjectDigest, ignoreCase = true).orFalse()) {
            return "rekor_body_is_not_this_action"
        }
        val auditPath =
            proof.inclusionHashesHex.map { Rfc6962.hexToBytes(it) ?: return "rekor_proof_path_malformed" }
        val root = Rfc6962.hexToBytes(proof.rootHashHex) ?: return "rekor_root_malformed"
        if (!Rfc6962.verifyInclusion(body, proof.logIndex, proof.treeSize, auditPath, root)) {
            return "rekor_inclusion_proof_invalid"
        }
        return null
    }

    fun verifies(
        proof: Proof,
        expectedSubjectDigest: String,
        nowEpochSeconds: Long,
    ): Boolean = refusal(proof, expectedSubjectDigest, nowEpochSeconds) == null

    private fun freshness(
        integratedTime: Long,
        nowEpochSeconds: Long,
    ): Boolean {
        if (integratedTime <= 0L) return false
        if (integratedTime - nowEpochSeconds > MAX_FUTURE_SKEW_SECONDS) return false
        return nowEpochSeconds - integratedTime <= MAX_ENTRY_AGE_SECONDS
    }

    /** The digest recorded inside a Rekor `hashedrekord` body. */
    @Suppress("TooGenericExceptionCaught") // an unreadable body is a refusal, not a crash
    fun recordedDigest(body: ByteArray): String? =
        try {
            val record = json.parseToJsonElement(String(body, Charsets.UTF_8)).jsonObject
            if (record["kind"]?.jsonPrimitive?.contentOrNull != "hashedrekord") return null
            val data = record["spec"]?.jsonObject?.get("data")?.jsonObject
            val hash = data?.get("hash")?.jsonObject
            val algorithm = hash?.get("algorithm")?.jsonPrimitive?.contentOrNull
            if (algorithm?.lowercase() != "sha256") return null
            hash["value"]?.jsonPrimitive?.contentOrNull?.takeIf { it.length == 64 }
        } catch (ignored: RuntimeException) {
            null
        }

    private fun bodyBytes(bodyBase64: String): ByteArray? {
        val decoded = runCatching { Base64.getDecoder().decode(bodyBase64) }
        return decoded.getOrNull()
    }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun hex(bytes: ByteArray): String = Rfc6962.toHex(bytes)

    private fun Boolean?.orFalse(): Boolean = this == true
}
