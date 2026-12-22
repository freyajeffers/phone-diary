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

    /**
     * The server answered, and the device this phone remembers is revoked.
     *
     * Deliberately not [DEVICE_UNKNOWN]: that one is a suspicion raised by any `PT403`,
     * which a deleted family, a re-bound row and a stale session all produce. This one is
     * a verified fact, returned only by the identity-verification RPC, and it is the one
     * case where the server has confirmed the row still exists and was deliberately
     * removed. The person holding the phone deserves to hear the difference.
     */
    const val DEVICE_REVOKED = "DEVICE_REVOKED"

    /**
     * The server confirmed this phone's row was reset from the family's page.
     *
     * A reset is the family's deliberate return-to-setup, not a fault, and it is not the
     * same as being removed: the row is still there, and pairing again lands on it.
     */
    const val DEVICE_RESET = "DEVICE_RESET"

    /**
     * This phone's own enrollment record cannot be read.
     *
     * The third failure class, and the one that had no way to be said at all before: the
     * setup screen was shown as though nothing had ever been stored, while a sealed copy
     * (or a corrupt one) sat on disk. It is a local problem, so it is fixed locally --
     * by a copy that still opens, or by pairing again -- and never by asking the server
     * anything.
     */
    const val ENROLLMENT_UNREADABLE = "ENROLLMENT_UNREADABLE"

    /** The session expired and could not be refreshed; only pairing fixes it. */
    const val REAUTH_REQUIRED = "REAUTH_REQUIRED"

    /**
     * The session on this phone cannot be renewed at all: it was stored or handed back
     * without a refresh token (or without an access token).
     *
     * Deliberately not [REAUTH_REQUIRED] and not [DEVICE_UNKNOWN]. [REAUTH_REQUIRED] means
     * a session that expired and could not be refreshed; [DEVICE_UNKNOWN] means the family
     * removed this phone. This one means the phone holds a session that was never usable
     * past its first hour, which is a different thing to say to the person holding it and
     * a different thing to look for in the logs.
     */
    const val SESSION_UNUSABLE = "SESSION_UNUSABLE"

    /**
     * Sync works, but this device has never received a policy, so nothing is being
     * collected. Not blocking — the phone is enrolled and waiting — but it must not be
     * described as recording, which is what it said before this existed.
     */
    const val NO_POLICY = "NO_POLICY"

    /**
     * A policy arrived and this phone refused it, so the update was not applied.
     *
     * Not a sync failure: the pass worked, the diary is intact, and the rules already
     * stored still apply. What did not happen is the change — and saying that out loud
     * is the difference between a child who knows their limits are still real and one
     * who reads the next block as a crash.
     */
    const val POLICY_REJECTED = "POLICY_REJECTED"

    /**
     * A rejection and its reason in one stored value.
     *
     * The reason rides along because two cases ask for different things: a changed
     * signing key is fixed only by pairing the phone again, while every other refusal
     * is the family's to fix from their page. `:` separates the two because the
     * constants themselves use `_`.
     */
    fun rejection(reason: String): String {
        if (reason.isBlank()) return POLICY_REJECTED
        return "$POLICY_REJECTED:${reason.trim()}"
    }

    /** The constant part of a stored problem, whatever detail it carries. */
    fun kind(problem: String): String = problem.substringBefore(':')

    /**
     * The first reason segment of a rejection, or "" for any other problem.
     * Handles `hardening_failed: <platform detail>`, where the detail is not the code.
     */
    fun rejectionKind(problem: String): String {
        if (kind(problem) != POLICY_REJECTED) return ""
        return problem.substringAfter(':', "").substringBefore(':').trim()
    }

    fun isBlocking(problem: String): Boolean {
        val constant = kind(problem)
        return constant == DEVICE_UNKNOWN ||
            constant == DEVICE_REVOKED ||
            constant == DEVICE_RESET ||
            constant == ENROLLMENT_UNREADABLE ||
            constant == REAUTH_REQUIRED ||
            constant == SESSION_UNUSABLE
    }

    /**
     * The state worth reporting, from what the phone knows.
     *
     * A recorded problem wins. Otherwise a phone that has synced but holds no policy is
     * [NO_POLICY] — this is the whole distinction the setup screen was missing: it is
     * not broken, and it is not recording.
     */
    fun effective(
        problem: String,
        lastSyncAtEpochMillis: Long,
        policyRevision: Int,
    ): String =
        when {
            problem.isNotBlank() -> problem
            lastSyncAtEpochMillis > 0 && policyRevision == 0 -> NO_POLICY
            else -> ""
        }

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
        return when (kind(problem)) {
            NO_POLICY ->
                // "Nothing is being recorded" was false: the family page shows this
                // phone's usage totals from the moment it pairs, because they are seeded
                // from Android's own counters. Telling the child that nothing is recorded
                // while the parent can read their app usage is the partial truth this
                // product exists not to tell.
                "This phone is set up for $family. Only app usage totals have been " +
                    "reported so far; $family has not chosen what else to record — that " +
                    "is set on the parent's page, and takes effect on the next check-in."
            DEVICE_UNKNOWN ->
                // "Nothing is being recorded" was the opposite of what this screen shows.
                // The same page lists today's saved activity and a limit still being
                // enforced locally, so a child read the banner as a lie — the one thing a
                // transparency screen cannot afford. Three different things were being
                // said with one word: nothing is *sent* from here, the phone keeps
                // *recording* into its own diary, and rules already downloaded still
                // *apply*. Say which is which.
                // Deliberately silent about whether limits still apply: enforcement is
                // the guard's business, and this screen already carries that banner
                // ("Limits cannot stop apps yet") when the service is off. Claiming
                // enforcement here made the page contradict itself a second way.
                "This phone is no longer registered with $family, so nothing new is " +
                    "being sent to them. What it has already recorded stays here. " +
                    "Pair it again to reconnect."
            // The verified sibling of the line above. That one is what a refused call
            // suggests; this one is what the server said when asked directly, so it can
            // be stated as a fact and can name what the family did.
            DEVICE_REVOKED ->
                "$family has removed this phone from their family, so nothing new is " +
                    "being sent to them. What it has already recorded stays here. " +
                    "A parent can add it back by pairing it again."
            // A reset is not a removal: the family kept the row and meant to start this
            // phone over. Saying "removed" would be false, and saying nothing would leave
            // the same setup screen the reset was supposed to explain.
            DEVICE_RESET ->
                "$family set this phone up again from their page, so it needs to be paired " +
                    "once more. What it has already recorded stays here."
            // Local, not server: the record on this phone could not be read. The diary
            // itself is a separate store and is not what failed, so the sentence does not
            // claim it is gone -- it says what was lost (the phone's own setup record)
            // and what fixes it (pairing again, which adopts the same device row).
            ENROLLMENT_UNREADABLE ->
                "This phone's own setup record could not be read, so it cannot tell whether " +
                    "it is still connected to $family. Its diary is a separate store and has " +
                    "not been touched. Pairing it again reconnects it to the same phone entry."
            REAUTH_REQUIRED ->
                "This phone's sign-in has expired, so it has stopped reporting to " +
                    "$family. Pair it again."
            // The sibling of the line above, said differently on purpose: nothing expired
            // here. The session this phone was given could never be renewed, so it stopped
            // reporting at the first hour no matter what anyone did. The person holding it
            // needs the same action and a different expectation of what pairing will fix.
            SESSION_UNUSABLE ->
                "This phone's sign-in could not be kept up to date, so it has stopped " +
                    "reporting to $family. Pair it again."
            POLICY_REJECTED -> {
                // "Refused" is the phone's act, not the child's, and it is not a broken
                // phone: the upload worked, the diary is intact, and the rules already
                // stored still apply. Leaving that last part out would let the next
                // block read as a failure of the limits themselves.
                val base =
                    "A new copy of the limits from $family arrived, but this phone would not " +
                        "accept it, so it was not applied. The limits already on this phone " +
                        "still apply."
                when (rejectionKind(problem)) {
                    // The one refusal a child can be told the fix for: the pinned key is
                    // the trust anchor, so only a fresh pairing can replace it.
                    "key_changed" ->
                        "$base This phone no longer recognises the key $family signs with, " +
                            "so it has to be paired again."
                    else -> "$base $family can see this on their page."
                }
            }
            // Every healthy sentence names the family. Without it the person holding the
            // phone can confirm that *something* is recording but not for whom — and this
            // is the child's device, where "who is this reporting to" is the whole
            // question. `family` was already computed here and used only when something
            // had gone wrong.
            else ->
                when {
                    lastSyncAtEpochMillis <= 0 ->
                        "Waiting for the first sync. Recording to $family starts on the next " +
                            "one, usually within fifteen minutes."
                    else -> {
                        val minutes =
                            ((nowEpochMillis - lastSyncAtEpochMillis) / 60_000L)
                                .coerceAtLeast(0)
                        when {
                            minutes < 2 -> "Synced just now. Recording to $family."
                            minutes < 60 -> "Recording to $family. Last synced ${staleFor(minutes)} ago."
                            else ->
                                "Recording to $family, but it has not synced for ${staleFor(minutes)}. " +
                                    "That usually means the phone has been off or offline."
                        }
                    }
                }
        }
    }

    private const val DAY_MINUTES = 24L * 60

    /**
     * A length of quiet as a person says it: `1 hour`, `5 hours`, `1 day`, `2 days`.
     *
     * The stale sentence was assembled from a bare hour count, so the second half of the
     * first day read "1 hours" and a phone off overnight read "24 hours" — two numbers
     * the reader has to divide before they mean anything, in the one sentence that exists
     * to say how long the phone has been quiet. Rounding down is on purpose: twenty-three
     * hours and fifty-nine minutes is not a day.
     */
    fun staleFor(minutes: Long): String {
        val span = minutes.coerceAtLeast(0)
        return when {
            span < 60 -> count(span, "minute")
            span < DAY_MINUTES -> count(span / 60, "hour")
            else -> count(span / DAY_MINUTES, "day")
        }
    }

    private fun count(
        amount: Long,
        unit: String,
    ): String = if (amount == 1L) "1 $unit" else "$amount ${unit}s"
}
