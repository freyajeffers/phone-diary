package com.jeffers.phonediary.data

/**
 * The server answers errors as SQLSTATE `PTxxx` so PostgREST maps them to a
 * status. The client must branch on the code, never on the message: messages
 * are for humans and will change.
 */
enum class ApiError {
    UNAUTHENTICATED, // PT401
    AUTH_SESSION_INVALID, // local auth response was unusable

    // The auth endpoint answered 2xx but the session in it cannot be used or renewed
    // (no/blank/malformed refresh token, or no access token). Kept apart from both
    // UNAUTHENTICATED (the server refused us) and AUTH_SESSION_INVALID (an auth response
    // we could not read at all) because this one means the *server* handed back a broken
    // session: nothing about it improves by retrying, and the user has to pair again.
    AUTH_SESSION_UNUSABLE,

    // The refresh itself was refused: the stored refresh token is spent, revoked or
    // unknown, or the auth endpoint answered with no usable session. Distinct from
    // UNAUTHENTICATED (a fresh 401 on a request that may still be retried) because here
    // the renewable half of the session is gone: retrying with the same token can only
    // fail again, and presenting it a second time is what trips GoTrue's reuse detection
    // and revokes the whole token family.
    AUTH_REFRESH_FAILED,

    // The device row is gone, or this phone is no longer a member of the family.
    FORBIDDEN, // PT403
    NOT_FOUND, // PT404
    CONFLICT_STATE, // PT409
    EXPIRED, // PT410
    STALE_REVISION, // PT412
    PAYLOAD_TOO_LARGE, // PT413
    VALIDATION_FAILED, // PT400
    POLICY_INVALID, // PT422
    RATE_LIMITED, // PT429
    UNKNOWN,
    ;

    companion object {
        fun fromCode(code: String?): ApiError =
            when (code) {
                "PT400" -> VALIDATION_FAILED
                "PT401" -> UNAUTHENTICATED
                "PT403" -> FORBIDDEN
                "PT404" -> NOT_FOUND
                "PT409" -> CONFLICT_STATE
                "PT410" -> EXPIRED
                "PT412" -> STALE_REVISION
                "PT413" -> PAYLOAD_TOO_LARGE
                "PT422" -> POLICY_INVALID
                "PT429" -> RATE_LIMITED
                else -> UNKNOWN
            }
    }
}

/**
 * What the sync loop should do next, given the error. Keeping this decision in
 * one place stops "retry everything" from becoming the accidental policy.
 */
enum class SyncAction { RETRY_LATER, RETRY_NOW, RE_AUTHENTICATE, DROP_AND_REPORT, SURFACE_TO_USER }

fun ApiError.syncAction(): SyncAction =
    when (this) {
        // A session the server itself handed back broken is not retried and does not
        // pretend the network failed: it is surfaced, with its own problem value.
        ApiError.AUTH_SESSION_UNUSABLE -> SyncAction.SURFACE_TO_USER
        // Re-pairing is the only fix for a refresh token the server has burned, and a
        // retry would present it again (reuse detection revokes the family). Same human
        // action as an expired session, so it takes the same route.
        ApiError.AUTH_REFRESH_FAILED -> SyncAction.RE_AUTHENTICATE
        ApiError.AUTH_SESSION_INVALID -> SyncAction.RE_AUTHENTICATE
        ApiError.RATE_LIMITED -> SyncAction.RETRY_LATER
        ApiError.UNAUTHENTICATED -> SyncAction.RE_AUTHENTICATE
        // A conflict or a stale revision means this batch is no longer meaningful:
        // retrying it forever would never succeed.
        ApiError.CONFLICT_STATE, ApiError.STALE_REVISION, ApiError.EXPIRED -> SyncAction.DROP_AND_REPORT
        // A payload the server refuses is a client bug: shrinking and retrying once
        // is reasonable, but it must be visible rather than silent.
        ApiError.PAYLOAD_TOO_LARGE -> SyncAction.DROP_AND_REPORT
        // A batch refused for its *content* is a batch problem, never a device problem.
        // The sync path bisects it first (PoisonPill) and drops the rows that cannot be
        // accepted; treating the refusal as "this phone is no longer in the family" is what
        // made a single malformed event look like a revoked device and pinned the queue.
        ApiError.VALIDATION_FAILED, ApiError.POLICY_INVALID -> SyncAction.RETRY_LATER
        ApiError.FORBIDDEN, ApiError.NOT_FOUND -> SyncAction.SURFACE_TO_USER
        ApiError.UNKNOWN -> SyncAction.RETRY_LATER
    }

/**
 * The problem to remember for this error, or null when nothing should be remembered.
 *
 * Separate from [syncAction] because "what to do next" and "what to tell the person
 * later" are different questions: a network failure is worth retrying and is not a
 * problem to store, while the two refusals that both end in re-pairing are stored under
 * different values because they mean different things. [SyncProblem.SESSION_UNUSABLE] is
 * the one this exists for: a sign-in that was handed back broken must never be filed as
 * an expired session or as a phone the family removed.
 */
fun ApiError.syncProblem(): String? =
    when (this) {
        ApiError.AUTH_SESSION_UNUSABLE -> SyncProblem.SESSION_UNUSABLE
        // A refresh the server refused is an expired session, not a removed phone: the
        // token family is gone, and re-pairing is what restores it.
        ApiError.AUTH_REFRESH_FAILED,
        ApiError.AUTH_SESSION_INVALID,
        ApiError.UNAUTHENTICATED,
        -> SyncProblem.REAUTH_REQUIRED
        // NOT_FOUND is not included: a content RPC can answer it for a missing row, and
        // filing that as "the family removed this phone" is the conflation the audit found.
        ApiError.FORBIDDEN -> SyncProblem.DEVICE_UNKNOWN
        else -> null
    }
