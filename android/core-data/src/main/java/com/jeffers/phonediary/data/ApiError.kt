package com.jeffers.phonediary.data

/**
 * The server answers errors as SQLSTATE `PTxxx` so PostgREST maps them to a
 * status. The client must branch on the code, never on the message: messages
 * are for humans and will change.
 */
enum class ApiError {
    UNAUTHENTICATED, // PT401
    AUTH_SESSION_INVALID, // local auth response was unusable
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
