package com.jeffers.phonediary.data

import com.jeffers.phonediary.guard.BonusStore
import com.jeffers.phonediary.guard.PauseStore
import java.time.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Collects and applies the commands the family has queued for this device.
 *
 * Every command is acknowledged explicitly — applied or rejected — because the
 * server treats "delivered" as "seen", not "done". A parent who grants bonus
 * time should be able to see that the phone acted on it, rather than guessing
 * from a usage chart.
 *
 * The only command kind handled here is `bonus_time`; anything else is rejected
 * with `unsupported` rather than silently dropped, so an unimplemented command
 * shows up as a refusal instead of a mystery.
 */
object CommandApplier {

    sealed interface Outcome {
        /**
         * @param refreshPolicy set when a `policy_refresh` arrived: the worker
         *   should re-fetch the policy so a parent's "send it now" takes effect
         *   this cycle rather than the next.
         */
        data class Applied(val commands: Int, val refreshPolicy: Boolean = false) : Outcome
        data class Failed(val reason: String) : Outcome
        data object Nothing : Outcome
    }

    fun apply(api: PhoneDiaryApi, bonuses: BonusStore, pauses: PauseStore): Outcome {
        val commands = api.fetchCommands()
        if (commands.isEmpty()) return Outcome.Nothing

        var applied = 0
        var lastError: String? = null
        var refreshPolicy = false

        for (command in commands) {
            val id = command["command_id"]?.jsonPrimitive?.contentOrNull
            val kind = command["kind"]?.jsonPrimitive?.contentOrNull

            if (id == null || kind == null) {
                lastError = "malformed command"
                continue
            }

            when (kind) {
                "bonus_time" -> {
                    val payload = command["payload"] as? JsonObject
                    val packageName = payload?.get("package")?.jsonPrimitive?.contentOrNull
                    val minutes = payload?.get("minutes")?.jsonPrimitive?.contentOrNull?.toIntOrNull()

                    if (packageName == null || minutes == null || minutes <= 0) {
                        api.ackCommand(id, "rejected", "malformed_payload")
                        lastError = "bonus_time without package or minutes"
                        continue
                    }

                    bonuses.addGrant(packageName, minutes)
                    api.ackCommand(id, "applied", null)
                    applied++
                }

                "pause" -> {
                    // Time-boxed by the command's own expiry, so a lost resume
                    // cannot leave a phone paused forever.
                    val until = command["expires_at"]?.jsonPrimitive?.contentOrNull
                        ?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
                        ?: (System.currentTimeMillis() + DEFAULT_PAUSE_MILLIS)

                    pauses.pauseUntil(until)
                    api.ackCommand(id, "applied", null)
                    applied++
                }

                "resume" -> {
                    pauses.resume()
                    api.ackCommand(id, "applied", null)
                    applied++
                }

                "policy_refresh" -> {
                    // The device already fetches the policy every cycle; this
                    // asks for it now, so an impatient parent does not wait for
                    // the next window.
                    refreshPolicy = true
                    api.ackCommand(id, "applied", null)
                    applied++
                }

                // Not implemented yet. Reporting it is better than pretending.
                else -> {
                    api.ackCommand(id, "rejected", "unsupported")
                    lastError = "unsupported command: $kind"
                }
            }
        }

        return if (applied > 0) {
            Outcome.Applied(applied, refreshPolicy)
        } else {
            Outcome.Failed(lastError ?: "no commands applied")
        }
    }

    /** One hour, matching the default TTL used when a parent issues a pause. */
    private const val DEFAULT_PAUSE_MILLIS = 60 * 60 * 1000L
}
