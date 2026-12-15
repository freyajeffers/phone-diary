package com.jeffers.phonediary.data

/**
 * What to do with a notification that arrived under a key the queue already knows.
 *
 * Two behaviours, and the difference is consent (R6-05). Without notification text the
 * queue keeps one row per conversation and updates it: a chat that posts twenty times is
 * one diary line, because the only thing that changed is a counter nobody can read. Once
 * the child has agreed to share notification text, replacing the row deletes words the
 * child agreed to share and the parent may already have read on the phone — the update is
 * a *new message*, not a new state of the same one. So the queue appends a row per
 * distinct content hash, capped per thread, and says so with an ordinary event rather than
 * silently dropping the oldest.
 *
 * Pure, so the two rules are asserted on the JVM: the repo has no Robolectric and no
 * instrumented coverage of `EventStore`, and a rule that is only asserted on a device is a
 * rule nobody checks in CI.
 */
object ThreadAppend {
    /**
     * Rows kept per conversation when the text is consented.
     *
     * Eight is chosen to match what a parent can read at a glance: enough to see a burst of
     * messages, small enough that one noisy group chat cannot fill the upload queue. Beyond
     * the cap the oldest entry for that key is dropped — and the drop is visible, because
     * the queue's own [com.jeffers.phonediary.data.QueueOverflow] receipt counts rows that
     * leave, so the diary never loses a message without saying that a limit was reached.
     */
    const val MAX_ENTRIES_PER_THREAD: Int = 8

    enum class Action {
        /** Write a new row. */
        APPEND,

        /** Rewrite the oldest row for this key in place — one line per conversation. */
        REPLACE_OLDEST,

        /** The same content hash is already queued: nothing happened. */
        UNCHANGED,
    }

    /**
     * @param existingHashes the content hashes already queued for this notification key, in
     *   queue order. A null entry is a row written before content hashes existed; it is
     *   distinct from everything, because guessing it is equal would lose a message.
     * @param freshHash the incoming event's content hash, when it carries text.
     * @param textConsented whether the child has consented to `notification_text`.
     * @param cap rows kept per thread while the text is consented.
     */
    data class Plan(
        val action: Action,
        val evict: Int = 0,
    )

    fun plan(
        existingHashes: List<String?>,
        freshHash: String?,
        textConsented: Boolean,
        cap: Int = MAX_ENTRIES_PER_THREAD,
    ): Plan {
        if (existingHashes.isEmpty()) return Plan(Action.APPEND)
        if (!textConsented) {
            // One row per conversation. An unchanged repost is not a new event; a changed one
            // is the same line updated in place, which is what "no text" makes possible.
            val unchanged = freshHash != null && freshHash == existingHashes.firstOrNull()
            return if (unchanged) Plan(Action.UNCHANGED) else Plan(Action.REPLACE_OLDEST)
        }
        // Consented: every distinct message is its own row. A repeat of something already
        // queued (a notification the app re-posts on every update tick) is not.
        if (freshHash != null && existingHashes.any { it == freshHash }) return Plan(Action.UNCHANGED)
        val afterInsert = existingHashes.size + 1
        return Plan(Action.APPEND, evict = maxOf(0, afterInsert - cap.coerceAtLeast(1)))
    }
}
