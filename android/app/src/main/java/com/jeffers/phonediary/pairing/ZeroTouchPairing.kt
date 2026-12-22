package com.jeffers.phonediary.pairing

import com.jeffers.phonediary.data.ApiError

/** What the worker should do about a failed redemption: try again, or stop. */
enum class ZeroTouchStep {
    RETRY,
    ABANDON,
}

/**
 * When a failed zero-touch pairing is worth another attempt.
 *
 * The distinction is the whole point of the retry: a token is fifteen minutes old at most,
 * so every failure is against a clock. Retrying a refusal the server will refuse again —
 * an expired, revoked, already-spent or unknown token — burns battery and, worse, keeps
 * the phone looking busy while a parent waits for a device that is never going to appear.
 * Retrying a bad minute of Wi-Fi is how a setup that began during a school pickup still
 * finishes on the drive home.
 *
 * A pure function with no Android in it, so the table below is a unit test rather than a
 * story about a phone in a drawer.
 */
object ZeroTouchPairing {
    /**
     * Six attempts at WorkManager's exponential backoff (30s doubling) is about thirty
     * minutes — twice the token's life. Past that the token cannot be live, so a seventh
     * attempt would be a request guaranteed to fail.
     */
    const val MAX_ATTEMPTS = 6

    /**
     * `error` is the server's verdict, or null for a transport failure (no network, TLS,
     * a timeout) where the server never answered.
     */
    fun decide(
        attempt: Int,
        error: ApiError?,
    ): ZeroTouchStep =
        when (error) {
            // The four refusals a token gets, plus the ones that mean this build and this
            // backend disagree. None of them improve by being asked again.
            ApiError.NOT_FOUND,
            ApiError.FORBIDDEN,
            ApiError.CONFLICT_STATE,
            ApiError.EXPIRED,
            ApiError.VALIDATION_FAILED,
            ApiError.PAYLOAD_TOO_LARGE,
            ApiError.POLICY_INVALID,
            ApiError.STALE_REVISION,
            ApiError.AUTH_SESSION_INVALID,
            ApiError.AUTH_SESSION_UNUSABLE,
            // A refused refresh means the stored token family is gone; this worker signs
            // in anonymously at the start of every attempt, so the next attempt would
            // present the same burned token. Abandon rather than retry it.
            ApiError.AUTH_REFRESH_FAILED,
            -> ZeroTouchStep.ABANDON

            // An expired session is recoverable: this worker signs in anonymously at the
            // start of every attempt.
            ApiError.UNAUTHENTICATED,
            ApiError.RATE_LIMITED,
            ApiError.UNKNOWN,
            null,
            -> if (attempt + 1 >= MAX_ATTEMPTS) ZeroTouchStep.ABANDON else ZeroTouchStep.RETRY
        }
}
