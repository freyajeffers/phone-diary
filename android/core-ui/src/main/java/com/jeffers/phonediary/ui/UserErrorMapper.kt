package com.jeffers.phonediary.ui

/**
 * Contract for converting internal failures and diagnostic tokens into plain sentences safe for
 * display on screen.
 *
 * Kept in `:core-ui` with zero domain dependencies so every screen can require safe error mapping
 * while domain-specific `ApiException` translation lives in `:core-data`. Implementations must
 * never return raw `Throwable.message`, stack traces, `PT...` server codes, or snake_case tokens.
 */
interface UserErrorMapper {
    fun message(
        error: Throwable?,
        fallback: String = DEFAULT_FALLBACK,
    ): String

    fun messageForDetail(
        detail: String?,
        fallback: String = DEFAULT_FALLBACK,
    ): String = fallback.ifBlank { DEFAULT_FALLBACK }

    companion object {
        const val DEFAULT_FALLBACK: String = "Something went wrong. Please try again."

        /**
         * Safe default fallback in `:core-ui`: strips any raw [Throwable.message] or diagnostic
         * token and always returns a plain-language sentence.
         */
        val Default: UserErrorMapper =
            object : UserErrorMapper {
                override fun message(
                    error: Throwable?,
                    fallback: String,
                ): String = fallback.ifBlank { DEFAULT_FALLBACK }

                override fun messageForDetail(
                    detail: String?,
                    fallback: String,
                ): String = fallback.ifBlank { DEFAULT_FALLBACK }
            }
    }
}
