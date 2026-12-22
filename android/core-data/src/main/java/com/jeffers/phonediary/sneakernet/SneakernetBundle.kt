package com.jeffers.phonediary.sneakernet

import com.jeffers.phonediary.data.DeviceEvent
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The document inside a sneakernet container.
 *
 * Two directions, one shape:
 *
 *  * **`events`** — the phone's unsent queue, carried to a machine that has a connection.
 *  * **`policy`** — the family's latest signed policy, carried to a phone that does not.
 *
 * Both carry `family_id` and `device_id` so the receiving side can refuse a bundle that is
 * not about the phone in front of it, and `created_at` so a stale file is visible rather
 * than silently applied. The policy payload is the same six fields `rpc_fetch_policy_v1`
 * returns, unchanged: the receiver verifies the signature exactly as it would over the
 * network, because a file is not a more trustworthy transport than HTTPS.
 */
object SneakernetBundle {
    /** Names the document, so a JSON file from anywhere else is refused by name. */
    const val FORMAT: String = "phone-diary-sneakernet"

    const val VERSION: Int = 1

    const val KIND_POLICY: String = "policy"
    const val KIND_EVENTS: String = "events"

    /**
     * The largest document this app will open.
     *
     * A bundle is a queue of at most 500 events or one policy; anything near this ceiling
     * is not a bundle, and opening it would mean holding a stranger's file in memory on a
     * child's phone.
     */
    const val MAX_BYTES: Int = 4 * 1024 * 1024

    private val json =
        Json {
            encodeDefaults = false
            explicitNulls = false
            ignoreUnknownKeys = true
            prettyPrint = false
        }

    /** A file that decodes as JSON but is not a bundle this app can act on. */
    class NotABundle(
        message: String,
    ) : Exception(message)

    @Serializable
    data class PolicyPayload(
        val revision: Int,
        val canonical: String,
        val sha256: String,
        @SerialName("key_id") val keyId: String,
        @SerialName("signing_key") val signingKey: String,
        val signature: String,
        /**
         * 1: the signature covers [canonical]. 2: it covers [signedPayload], the tagged
         * canonical envelope, which is the only kind the signing function emits now.
         *
         * Defaulted so a bundle written before the v2 cutover still reads, and so the
         * retired-v1 allowance on the offline path has something to allow. A value this
         * build does not know is passed through and refused by the shared decision, never
         * rounded down to v1 here.
         */
        @SerialName("envelope_version") val envelopeVersion: Int = 1,
        /** v2 only: base64 of the exact bytes the signature covers. Absent is a refusal. */
        @SerialName("signed_payload") val signedPayload: String? = null,
    )

    @Serializable
    data class Body(
        val format: String = FORMAT,
        val version: Int = VERSION,
        val kind: String,
        @SerialName("created_at") val createdAt: String,
        @SerialName("family_id") val familyId: String? = null,
        @SerialName("device_id") val deviceId: String? = null,
        val policy: PolicyPayload? = null,
        val events: List<DeviceEvent> = emptyList(),
    )

    /** The phone's queue, ready to be sealed. */
    fun eventsBody(
        events: List<DeviceEvent>,
        familyId: String,
        deviceId: String,
        createdAt: String,
    ): ByteArray =
        encode(
            Body(
                kind = KIND_EVENTS,
                createdAt = createdAt,
                familyId = familyId,
                deviceId = deviceId,
                events = events,
            ),
        )

    /** One signed policy, ready to be sealed. */
    fun policyBody(
        policy: PolicyPayload,
        familyId: String,
        deviceId: String,
        createdAt: String,
    ): ByteArray =
        encode(
            Body(
                kind = KIND_POLICY,
                createdAt = createdAt,
                familyId = familyId,
                deviceId = deviceId,
                policy = policy,
            ),
        )

    fun encode(body: Body): ByteArray = json.encodeToString(Body.serializer(), body).toByteArray()

    /**
     * Parses and checks the document.
     *
     * The check is about *shape*, not trust: a policy bundle is only believed after its
     * Ed25519 signature verifies, and an events bundle is only ingested by an account that
     * owns the device it names.
     */
    fun read(bytes: ByteArray): Body {
        if (bytes.size > MAX_BYTES) {
            throw NotABundle(TOO_LARGE)
        }
        val body =
            runCatching { json.decodeFromString(Body.serializer(), bytes.decodeToString()) }
                .getOrElse { throw NotABundle(NOT_A_BUNDLE) }
        requireEnvelope(body)
        return body
    }

    /** The document's own claims: what it is, and which format version it speaks. */
    private fun requireEnvelope(body: Body) {
        if (body.format != FORMAT) throw NotABundle(NOT_A_BUNDLE)
        if (body.version > VERSION) throw NotABundle("That bundle was written by a newer version of the app.")
        requirePayload(body)
    }

    /** And that it actually carries the thing its kind promises. */
    private fun requirePayload(body: Body) {
        when (body.kind) {
            KIND_POLICY -> if (body.policy == null) throw NotABundle("That policy bundle carries no policy.")
            KIND_EVENTS -> if (body.events.isEmpty()) throw NotABundle("That bundle carries no events.")
            else -> throw NotABundle("That bundle is of a kind this app does not know.")
        }
    }

    private const val NOT_A_BUNDLE = "That file is not a Phone Diary bundle."
    private const val TOO_LARGE = "That file is too large to be a Phone Diary bundle."
}
