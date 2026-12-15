package com.jeffers.phonediary.update

/**
 * What the updater is willing to read off the network (R12-AN-05).
 *
 * The transport used to follow up to two redirects within the repository host and accept any
 * `2xx` answer. Both were the same mistake in two places: a redirect is a *different* URL
 * answering the question, and `204`/`206` are answers that carry no archive — a `206` is a
 * range, and a range of an APK is not the APK. Neither is a place to discover a signature
 * failure later, so the rule is stated once, as a value that can be tested without a socket.
 *
 * The content type is checked because the thing that makes an APK safe here is the *pinned
 * signature inside it*, verified after the bytes land — but a response of any type can be
 * those bytes' worth of something else, and a `text/html` error page that happens to be
 * small is exactly the case where a later hash check reports "the repository lied" instead of
 * "this was never an archive". What the real repository serves is pinned by tests:
 * `application/vnd.android.package-archive` for an APK, `application/json` for the index,
 * `application/java-archive` for `entry.jar`.
 */
internal object SelfUpdateTransport {
    /** The only success status. A ranged or empty answer is a refusal, not a download. */
    const val OK = 200

    val APK_TYPES = setOf("application/vnd.android.package-archive", "application/octet-stream")
    val INDEX_TYPES = setOf("application/json")
    val ARCHIVE_TYPES = setOf("application/java-archive", "application/zip")

    /** The answer to one response, before a byte of it is read. */
    sealed interface Verdict {
        data object Accept : Verdict

        data class Refuse(
            val reason: String,
        ) : Verdict
    }

    /**
     * @param status the response code
     * @param contentType the `Content-Type` header, parameters and all
     * @param accepted the media types this request may return
     */
    fun verdict(
        status: Int,
        contentType: String?,
        accepted: Set<String>,
    ): Verdict {
        if (status in 300..399) return Verdict.Refuse("repository redirect refused (HTTP $status)")
        if (status != OK) return Verdict.Refuse("repository returned HTTP $status")
        val mediaType = mediaTypeOf(contentType)
        if (mediaType.isEmpty()) return Verdict.Refuse("repository response declared no content type")
        if (mediaType !in accepted) return Verdict.Refuse("repository returned $mediaType")
        return Verdict.Accept
    }

    /** `application/json; charset=utf-8` is `application/json`; a bare type is itself. */
    private fun mediaTypeOf(contentType: String?): String =
        contentType
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase()
            .orEmpty()
}
