package com.jeffers.phonediary.data

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * What a re-pair asks the server to do, with the identity the phone already holds.
 *
 * [installId] and [deviceId] are both sent for the verify step: the install id alone is a
 * claim anyone could copy out of a backup, and the device id alone names a row without
 * proving this phone is it. The server answers only when the two agree.
 */
data class RePairRequest(
    val code: String,
    val nickname: String,
    val publicKeyPem: String,
    val keyFingerprint: String,
    val installId: String,
    val deviceId: String,
    val familyId: String,
)

/** The server's two answers a re-pair needs, as functions so a test can stand in for them. */
class RePairExchange(
    val verify: (installId: String, deviceId: String, familyId: String?) -> DeviceIdentity,
    val enroll: (RePairRequest) -> JsonObject,
)

/** How a re-pair attempt ended. */
sealed interface RePairOutcome {
    /** The remembered row was confirmed and re-enrolled against: the same device id. */
    data class Reconnected(
        val enrollment: Enrollment,
        val identity: DeviceIdentity,
    ) : RePairOutcome

    /**
     * Nothing was enrolled.
     *
     * [problem] is what the home screen should keep saying, and [sentence] is what the
     * person who tried needs to read. [verified] is true when the server actually answered
     * about this phone (a revoked or foreign row), false when it could not be asked or
     * did not recognise the pair -- the two are different things to tell a parent.
     */
    data class Refused(
        val problem: String,
        val sentence: String,
        val verified: Boolean,
    ) : RePairOutcome
}

/**
 * The verify-first half of re-pairing, with no Android in it.
 *
 * An install that already remembers a device must never enroll over it blindly: the
 * pairing RPC adopts a row by install id and creates one when nothing matches, so a phone
 * that has lost its row (or is looking at another family's) would silently end up with a
 * second device row and half its diary's history on each. So the server is asked about
 * the exact remembered pair first, and the answer -- not the code the parent typed --
 * decides whether anything is enrolled.
 *
 * This is deliberately a pure function over an injected [RePairExchange]: the acceptance
 * criteria are about *which calls happen, in which order, against how many rows*, and that
 * is exactly what cannot be asserted by reading a Compose screen.
 */
object RePair {
    /**
     * Decides what a re-pair may do, from the server's verified answer.
     *
     * Revoked and reset rows are re-enrolled against on purpose: the family kept the row
     * and its history, and `rpc_enroll_device_v1` adopts it by install id. Only a row the
     * server cannot confirm stops the attempt, because there enrolling would create the
     * duplicate this whole path exists to prevent.
     */
    fun decide(identity: DeviceIdentity): RePairDecision =
        when (identity.state) {
            DeviceIdentityState.ACTIVE,
            DeviceIdentityState.REVOKED,
            DeviceIdentityState.WIPED,
            ->
                RePairDecision(
                    action = RePairAction.REUSE_EXISTING_ROW,
                    problem = identity.syncProblem(),
                    sentence = "",
                )
            DeviceIdentityState.FAMILY_MISMATCH ->
                RePairDecision(
                    action = RePairAction.SURFACE_AND_STOP,
                    problem = SyncProblem.DEVICE_UNKNOWN,
                    sentence =
                        "This phone is still registered to a different family, so it was not " +
                            "paired again. A parent has to remove it from that family's page first.",
                )
            DeviceIdentityState.UNKNOWN ->
                RePairDecision(
                    action = RePairAction.SURFACE_AND_STOP,
                    problem = SyncProblem.DEVICE_UNKNOWN,
                    sentence =
                        "The family's server no longer has this phone under the name it remembers. " +
                            "Nothing was changed. A parent can check the phone's page before this " +
                            "phone is set up again.",
                )
        }

    /**
     * Runs one verify-first re-pair.
     *
     * The order is the contract: verify, decide, and only then enroll. A refusal returns
     * before [RePairExchange.enroll] is ever called, so no code is spent and no row is
     * touched. A successful enroll is checked against the remembered device id -- the
     * server is expected to adopt that row, and an answer naming a different one means a
     * new row was made, which is reported as a failure rather than saved over the old
     * enrollment.
     *
     * @param previous the enrollment this phone already holds; its device id is the one
     *   that must be reused, and its family is what the verify step is scoped to.
     */
    fun run(
        previous: Enrollment,
        request: RePairRequest,
        exchange: RePairExchange,
    ): Result<RePairOutcome> =
        runCatching {
            require(request.deviceId == previous.deviceId) {
                "a re-pair must present the device this phone remembers"
            }
            require(request.familyId == previous.familyId) {
                "a re-pair must present the family this phone remembers"
            }
            val identity =
                exchange.verify(request.installId, request.deviceId, request.familyId)
            val decision = decide(identity)
            if (decision.action == RePairAction.SURFACE_AND_STOP) {
                return@runCatching RePairOutcome.Refused(
                    problem = decision.problem,
                    sentence = decision.sentence,
                    verified = identity.known,
                )
            }

            val answer = exchange.enroll(request)
            val returnedDeviceId =
                answer["device_id"]?.jsonPrimitive?.contentOrNull
                    ?: error("the server returned no device for this phone")
            val reused = answer["reused"]?.jsonPrimitive?.contentOrNull?.toBoolean() ?: false
            if (returnedDeviceId != previous.deviceId || !reused) {
                // The code is spent, so this cannot be retried as-is -- but saving the new id
                // would split the diary's history across two rows, which is worse than a
                // phone that needs a parent. Keep the old enrollment and say exactly what
                // happened.
                error(
                    "the server did not reconnect this phone to the device it remembered " +
                        "(expected ${previous.deviceId}, got $returnedDeviceId, reused=$reused)",
                )
            }
            val enrollment =
                previous.copy(
                    familyId = answer["family_id"]?.jsonPrimitive?.contentOrNull ?: previous.familyId,
                    familyName = answer["family_name"]?.jsonPrimitive?.contentOrNull ?: previous.familyName,
                    deviceName = request.nickname,
                    keyFingerprint = request.keyFingerprint,
                    publicKeyPem = request.publicKeyPem,
                    syncProblem = "",
                    syncProblemAtEpochMillis = 0,
                )
            RePairOutcome.Reconnected(enrollment, identity)
        }
}
