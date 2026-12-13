package com.jeffers.phonediary.media

import com.jeffers.phonediary.data.MediaRequestRow
import com.jeffers.phonediary.data.PhoneDiaryApi
import com.jeffers.phonediary.data.pendingMediaRequests
import com.jeffers.phonediary.data.recordMediaArtifact
import com.jeffers.phonediary.data.respondMediaRequest

/** The child-facing decision returned by the consent prompt. */
enum class MediaConsentAnswer {
    ACCEPTED,
    DECLINED,
    PERMISSION_DENIED,
}

fun interface MediaConsentPrompt {
    fun ask(request: MediaRequestRow): MediaConsentAnswer
}

/**
 * Polls the device-scoped ask queue and records the child's answer through the two Release 0.3
 * RPCs. The prompt is the only UI seam; callers must display it before invoking [answer].
 */
class MediaRequestCoordinator(
    private val api: PhoneDiaryApi,
    private val prompt: MediaConsentPrompt,
) {
    fun pollOnce(): List<MediaRequestRow> {
        val requests = api.pendingMediaRequests()
        requests.forEach { request ->
            answer(request, prompt.ask(request))
        }
        return requests
    }

    fun answer(
        request: MediaRequestRow,
        answer: MediaConsentAnswer,
    ) {
        api.respondMediaRequest(
            requestId = request.id,
            state =
                when (answer) {
                    MediaConsentAnswer.ACCEPTED -> "accepted"
                    MediaConsentAnswer.DECLINED -> "declined"
                    MediaConsentAnswer.PERMISSION_DENIED -> "permission_denied"
                },
        )
    }

    fun record(
        requestId: String,
        receipt: MediaCaptureGuard.Receipt,
    ) {
        api.recordMediaArtifact(
            requestId = requestId,
            durationSeconds = receipt.durationSeconds,
            byteSize = receipt.byteSize,
            sha256 = receipt.sha256,
        )
    }

    /** Answers the ask, then starts capture only after an explicit child acceptance. */
    suspend fun answerAndCapture(
        request: MediaRequestRow,
        answer: MediaConsentAnswer,
        capture: suspend (MediaRequestRow) -> Result<MediaCaptureReceipt>,
    ): Result<MediaCaptureReceipt>? {
        answer(request, answer)
        if (answer != MediaConsentAnswer.ACCEPTED) return null
        return capture(request)
    }
}
