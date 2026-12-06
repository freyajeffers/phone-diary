package com.jeffers.phonediary.push

/**
 * Decides whether the distributor's unregistration callback may delete the
 * server endpoint.
 *
 * The server keys push endpoints by device (`device_id` is the primary key), so
 * "delete the old endpoint" and "delete the current endpoint" are the same
 * statement. An explicit refresh therefore must not delete anything: the
 * replacement endpoint overwrites the row. A callback that arrives inside the
 * refresh window is the rotation's own echo, not the user removing push.
 */
object PushRegistrationRefreshIntentPolicy {
    /** Long enough to cover a slow distributor round trip, short enough to expire. */
    const val MAX_AGE_MS: Long = 5L * 60L * 1000L

    fun suppressServerCleanup(
        storedInstance: String?,
        storedAt: Long,
        callbackInstance: String?,
        now: Long,
    ): Boolean {
        if (storedInstance.isNullOrBlank()) return false
        if (callbackInstance != storedInstance) return false
        if (now < storedAt) return false
        return now - storedAt <= MAX_AGE_MS
    }
}
