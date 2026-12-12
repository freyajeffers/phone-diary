package com.jeffers.phonediary.media

/**
 * The decision that stands between a parent's ask and a camera or a microphone.
 *
 * The service that runs a capture is a few hundred lines of platform calls, and almost all of
 * the ways it can go wrong are decisions rather than plumbing: a request that lapsed while the
 * phone slept, a kill switch flipped a moment ago, a screenshot asked for on a phone that never
 * granted the screen-capture consent, a duration that arrives as thirty-one seconds. Those are
 * pure, so they live here and are tested without a device — the part W11-03's bench measures is
 * the hardware, not the arithmetic.
 *
 * Two rules are deliberate and load-bearing:
 *
 *   * Silence is never consent. The request's own `expiresAtMillis` is the only clock that
 *     matters, and reaching it refuses the capture even if every other gate is open.
 *   * Nothing is clamped. A thirty-one second recording is a refusal, not a thirty-second
 *     recording: a receipt that quietly shortened what happened is a lie in the one document a
 *     child is entitled to read.
 */
object MediaCaptureGuard {
    /** Thirty seconds, the ceiling `media_artifacts.duration_seconds` also enforces. */
    const val MAX_CAPTURE_MILLIS: Long = 30_000

    /** The window a kill switch has to take effect inside. */
    const val KILL_SWITCH_BUDGET_MILLIS: Long = 500

    /** How long a parent's ask stays answerable. */
    const val REQUEST_TTL_MILLIS: Long = 5 * 60 * 1000

    /** The largest artifact the server will accept, in bytes. */
    const val MAX_ARTIFACT_BYTES: Long = 52_428_800

    private const val HEX_SHA256 = "^[0-9a-f]{64}$"

    enum class Kind { PHOTO, SCREENSHOT, AUDIO, VIDEO }

    enum class Refusal {
        KILL_SWITCH_ON,
        CONSENT_WITHDRAWN,
        REQUEST_EXPIRED,
        UNKNOWN_KIND,
        REQUEST_MALFORMED,
        MEDIA_PROJECTION_MISSING,
    }

    data class Request(
        val id: String,
        val kind: Kind,
        val requestedAtMillis: Long,
        val expiresAtMillis: Long,
        val nonce: String,
    )

    sealed interface Decision {
        data object Allow : Decision

        data class Refuse(
            val reason: Refusal,
        ) : Decision
    }

    data class Receipt(
        val requestId: String,
        val kind: Kind,
        val durationSeconds: Double,
        val byteSize: Long,
        val sha256: String,
    )

    /**
     * The wire vocabulary, one word per kind. An unknown word answers null rather than a
     * default: a request the app cannot name is a request it cannot honestly answer.
     */
    fun kindFromWire(raw: String?): Kind? =
        when (raw?.trim()?.lowercase()) {
            "photo" -> Kind.PHOTO
            "screenshot" -> Kind.SCREENSHOT
            "audio" -> Kind.AUDIO
            "video" -> Kind.VIDEO
            else -> null
        }

    /**
     * Whether the capture may start now. The order of the checks is the order a person would
     * explain them in: the switch that turns everything off, then whether there is a request at
     * all, then consent, then the clock, then the permission the kind needs.
     */
    fun decide(
        request: Request?,
        nowMillis: Long,
        killSwitchOn: Boolean,
        collectionConsented: Boolean,
        mediaProjectionConsent: Boolean,
    ): Decision {
        if (killSwitchOn) return Decision.Refuse(Refusal.KILL_SWITCH_ON)
        if (request == null) return Decision.Refuse(Refusal.REQUEST_MALFORMED)
        if (request.id.isBlank() || request.nonce.isBlank()) {
            return Decision.Refuse(Refusal.REQUEST_MALFORMED)
        }
        if (!collectionConsented) return Decision.Refuse(Refusal.CONSENT_WITHDRAWN)
        if (nowMillis >= request.expiresAtMillis) return Decision.Refuse(Refusal.REQUEST_EXPIRED)
        if (request.kind == Kind.SCREENSHOT && !mediaProjectionConsent) {
            return Decision.Refuse(Refusal.MEDIA_PROJECTION_MISSING)
        }
        return Decision.Allow
    }

    /** The instant the capture must stop on its own, whether or not anyone is watching. */
    fun deadlineMillis(startedAtMillis: Long): Long = startedAtMillis + MAX_CAPTURE_MILLIS

    /** True once the hard cutoff has been reached. Inclusive: thirty seconds is the last frame. */
    fun shouldStop(elapsedMillis: Long): Boolean = elapsedMillis >= MAX_CAPTURE_MILLIS

    /**
     * Whether a kill switch kept its promise. The switch is flipped by a person watching the
     * screen; the capture is stopped by the service on its next tick. Anything outside
     * zero..500ms means the abort took too long or happened before the switch, and both are
     * facts worth failing a test over rather than rounding away.
     */
    fun abortedWithinBudget(
        switchAtMillis: Long,
        stoppedAtMillis: Long,
    ): Boolean {
        val elapsed = stoppedAtMillis - switchAtMillis
        return elapsed in 0..KILL_SWITCH_BUDGET_MILLIS
    }

    /**
     * The receipt the phone reports after a capture, or null when what happened is not a
     * capture this system will claim. Every rejection here is a shape the server would also
     * refuse, which is the point: the phone does not send a document it knows is invalid and
     * then blame the network for the loss.
     */
    fun receiptFor(
        request: Request?,
        startedAtMillis: Long,
        stoppedAtMillis: Long,
        byteSize: Long,
        sha256: String,
    ): Receipt? {
        if (request == null) return null
        val elapsed = stoppedAtMillis - startedAtMillis
        if (elapsed <= 0 || elapsed > MAX_CAPTURE_MILLIS) return null
        if (byteSize < 1 || byteSize > MAX_ARTIFACT_BYTES) return null
        if (!Regex(HEX_SHA256).matches(sha256)) return null
        val tenths = Math.round(elapsed / 100.0)
        return Receipt(
            requestId = request.id,
            kind = request.kind,
            durationSeconds = tenths / 10.0,
            byteSize = byteSize,
            sha256 = sha256,
        )
    }
}
