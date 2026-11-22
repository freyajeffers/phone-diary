package com.jeffers.phonediary.guard

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * How often the guard does the things it does, as the policy states them.
 *
 * Every one of these used to be a constant in this package: screen text every 20
 * seconds, app opens every 10 minutes, usage counters re-read every 10 minutes,
 * sync every 15. Those were guesses about load that a parent could neither see nor
 * change. Now they are `rules.capture`, with the same clamps the server applies —
 * enforced in both places because a device must not be able to flood the free tier
 * by ignoring its own policy, and the server must not be the only thing standing
 * between a typo and 100,000 rows.
 *
 * Parsing is pure so it can be tested without a Context.
 */
data class CapturePolicy(
    val screenTextSeconds: Long,
    val appOpenSeconds: Long,
    val usageReseedSeconds: Long,
    val syncMinutes: Long,
) {
    companion object {

        const val DEFAULT_SCREEN_TEXT_SECONDS = 10L
        const val DEFAULT_APP_OPEN_SECONDS = 10L
        const val DEFAULT_USAGE_RESEED_SECONDS = 600L
        const val DEFAULT_SYNC_MINUTES = 15L

        private val ranges = mapOf(
            "screen_text_seconds" to (5L to 600L),
            "app_open_seconds" to (1L to 3600L),
            "usage_reseed_seconds" to (60L to 3600L),
            "sync_minutes" to (15L to 240L),
        )

        val DEFAULT = CapturePolicy(
            screenTextSeconds = DEFAULT_SCREEN_TEXT_SECONDS,
            appOpenSeconds = DEFAULT_APP_OPEN_SECONDS,
            usageReseedSeconds = DEFAULT_USAGE_RESEED_SECONDS,
            syncMinutes = DEFAULT_SYNC_MINUTES,
        )

        /**
         * A malformed or out-of-range policy falls back to the default rather than
         * throwing: a bad policy must not stop the guard from recording anything.
         */
        fun fromPolicyBody(body: String?): CapturePolicy {
            if (body.isNullOrBlank()) return DEFAULT

            val capture = runCatching {
                Json.parseToJsonElement(body)
                    .jsonObject["rules"]
                    ?.jsonObject?.get("capture")
                    ?.jsonObject
            }.getOrNull() ?: return DEFAULT

            fun read(key: String, fallback: Long): Long {
                val value = runCatching {
                    capture[key]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                }.getOrNull() ?: return fallback
                val (min, max) = ranges.getValue(key)
                return value.coerceIn(min, max)
            }

            return CapturePolicy(
                screenTextSeconds = read("screen_text_seconds", DEFAULT_SCREEN_TEXT_SECONDS),
                appOpenSeconds = read("app_open_seconds", DEFAULT_APP_OPEN_SECONDS),
                usageReseedSeconds = read("usage_reseed_seconds", DEFAULT_USAGE_RESEED_SECONDS),
                syncMinutes = read("sync_minutes", DEFAULT_SYNC_MINUTES),
            )
        }
    }
}
