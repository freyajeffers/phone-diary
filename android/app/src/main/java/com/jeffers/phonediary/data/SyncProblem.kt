package com.jeffers.phonediary.data

/**
 * Why the last sync did not work, in terms the setup screen can act on.
 *
 * The screen used to say "This phone is set up" purely because a local file existed. If
 * the family was deleted, the device revoked, or the database restored from a backup,
 * that sentence stayed true on the phone while every sync was refused — a promise of
 * recording that would never happen. These values are what the server's answer is
 * translated into, and [sentence] is deliberately pure so the wording can be tested
 * without an Android runtime.
 */
object SyncProblem {
    /** The device row is gone, or this phone is no longer a member of the family. */
    const val DEVICE_UNKNOWN = "DEVICE_UNKNOWN"

    /** The session expired and could not be refreshed; only pairing fixes it. */
    const val REAUTH_REQUIRED = "REAUTH_REQUIRED"

    fun isBlocking(problem: String): Boolean =
        problem == DEVICE_UNKNOWN || problem == REAUTH_REQUIRED

    /**
     * What to tell this phone's owner, if anything.
     *
     * @param problem one of the constants, or "" when the last sync was fine
     * @param familyName the family this phone believes it joined
     * @param lastSyncAtEpochMillis 0 when this phone has never completed a sync
     * @param nowEpochMillis the clock to compare against
     */
    fun sentence(
        problem: String,
        familyName: String,
        lastSyncAtEpochMillis: Long,
        nowEpochMillis: Long,
    ): String {
        val family = familyName.ifBlank { "your family" }
        return when (problem) {
            DEVICE_UNKNOWN ->
                "This phone is no longer registered with $family. Nothing is being " +
                    "recorded. Pair it again to start over."
            REAUTH_REQUIRED ->
                "This phone's sign-in has expired, so it has stopped reporting to " +
                    "$family. Pair it again."
            // Every healthy sentence names the family. Without it the person holding the
            // phone can confirm that *something* is recording but not for whom — and this
            // is the child's device, where "who is this reporting to" is the whole
            // question. `family` was already computed here and used only when something
            // had gone wrong.
            else -> when {
                lastSyncAtEpochMillis <= 0 ->
                    "Waiting for the first sync. Recording to $family starts on the next " +
                        "one, usually within fifteen minutes."
                else -> {
                    val minutes = ((nowEpochMillis - lastSyncAtEpochMillis) / 60_000L)
                        .coerceAtLeast(0)
                    when {
                        minutes < 2 -> "Synced just now. Recording to $family."
                        minutes < 90 -> "Recording to $family. Last synced $minutes minutes ago."
                        else -> {
                            val hours = minutes / 60
                            "Recording to $family, but it has not synced for $hours hours. " +
                                "That usually means the phone has been off or offline."
                        }
                    }
                }
            }
        }
    }
}
