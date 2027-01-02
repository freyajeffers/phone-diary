package com.jeffers.phonediary.data

import com.jeffers.phonediary.ui.UserErrorMapper

/**
 * Application-level [UserErrorMapper] backed by `:core-data`'s [ErrorText].
 *
 * Bridges `:core-ui`'s domain-free contract to `:core-data`'s [ApiException] and transport
 * classification without adding any module dependency between `:core-ui` and `:core-data`.
 */
object ErrorTextUserErrorMapper : UserErrorMapper {
    override fun message(
        error: Throwable?,
        fallback: String,
    ): String = ErrorText.forUi(error, fallback)

    override fun messageForDetail(
        detail: String?,
        fallback: String,
    ): String = ErrorText.forDetail(detail, fallback)
}
