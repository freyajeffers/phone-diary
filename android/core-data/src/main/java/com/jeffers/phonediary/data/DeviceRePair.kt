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
    /**
     * Writes the binding the server just confirmed, and returns what it stored.
     *
     * It lives here rather than after [RePair.run] because the ordering *is* the contract
     * this file tests: once the code has been spent, the save runs whatever a cancel has
     * asked for. Defaulted so the decision-table tests can leave it out.
     */
    val save: (Enrollment) -> Enrollment = { it },
)

/**
 * One pairing attempt in flight, and the one question Cancel has to answer: has the code
 * been spent yet?
 *
 * The attempt is a latch, not a flag. Before [beginCommit] a cancel stops the attempt;
 * from the moment the server is about to be asked to spend the code, a cancel is refused
 * and the save that follows always runs. Both decisions are taken under one lock, so no
 * interleaving exists where the screen says "cancelled" while the phone writes the new
 * enrollment -- which is the failure this type exists to prevent.
 */
class PairingAttempt {
    private val lock = Any()
    private var cancelled = false
    private var committed = false

    /**
     * The person pressed Cancel.
     *
     * @return true only for the press that stops the attempt -- it will stop at its next
     *   checkpoint. False once the code has been committed to the server's answer (the
     *   caller must then let it finish) and false for a second press on an attempt that is
     *   already stopping.
     */
    fun cancel(): Boolean =
        synchronized(lock) {
            when {
                committed || cancelled -> false
                else -> {
                    cancelled = true
                    true
                }
            }
        }

    /** Throws [PairingCancelled] when a cancel has been honoured. */
    fun checkActive() {
        synchronized(lock) {
            if (cancelled) throw PairingCancelled()
        }
    }

    /**
     * The point of no return, taken immediately before the code is spent.
     *
     * @return false when a cancel got there first: nothing may be enrolled or saved then.
     */
    fun beginCommit(): Boolean =
        synchronized(lock) {
            if (cancelled) {
                false
            } else {
                committed = true
                true
            }
        }

    /** True once a cancel has been honoured; a committed attempt can never become this. */
    val isCancelled: Boolean
        get() = synchronized(lock) { cancelled }

    /** True while [cancel] would still succeed: nothing has been committed yet. */
    val canCancel: Boolean
        get() = synchronized(lock) { !committed && !cancelled }
}

/**
 * A pairing the person stopped before the server was asked to spend the code.
 *
 * It is a [kotlinx.coroutines.CancellationException] on purpose: the attempt is abandoned
 * mid-flight, and the coroutine machinery treats that as cancellation rather than as a
 * crash to report. It is a distinct type so the screen can tell it from a network failure
 * and say that nothing changed, and so nothing downstream mistakes it for a retryable
 * error with a server-side cause.
 */
class PairingCancelled : kotlinx.coroutines.CancellationException("the pairing was cancelled")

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
     * [attempt] is the cancel latch. It is checked after the server answers and before the
     * code is spent: a cancel up to that instant throws [PairingCancelled] and writes
     * nothing, so the phone keeps the enrollment it had. [PairingAttempt.beginCommit] is
     * taken immediately before the enroll call, and from then on the attempt cannot be
     * cancelled -- the save is part of the same committed region, because the server has
     * already bound the row and a "cancelled" phone that did not save would be one whose
     * server and disk disagree. The cancel is therefore never raced against the save; it is
     * refused by it.
     *
     * @param previous the enrollment this phone already holds; its device id is the one
     *   that must be reused, and its family is what the verify step is scoped to.
     */
    fun run(
        previous: Enrollment,
        request: RePairRequest,
        exchange: RePairExchange,
        attempt: PairingAttempt = PairingAttempt(),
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
            // A cancel while the server was answering: stop before anything is written.
            attempt.checkActive()
            val decision = decide(identity)
            if (decision.action == RePairAction.SURFACE_AND_STOP) {
                return@runCatching RePairOutcome.Refused(
                    problem = decision.problem,
                    sentence = decision.sentence,
                    verified = identity.known,
                )
            }

            // The point of no return: the code is about to be spent, so a cancel from here
            // on is refused and this attempt finishes its save.
            if (!attempt.beginCommit()) throw PairingCancelled()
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
            // Inside the committed region on purpose: the save is what makes the server's
            // binding true on this phone, so no cancel may be honoured between the two.
            RePairOutcome.Reconnected(exchange.save(enrollment), identity)
        }
}
