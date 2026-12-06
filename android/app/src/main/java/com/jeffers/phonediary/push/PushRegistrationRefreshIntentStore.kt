package com.jeffers.phonediary.push

import android.content.Context

/**
 * Remembers which connector generation was deliberately rotated, and when.
 *
 * Only the connector instance id and a timestamp are kept: no endpoint, no
 * key material. The value is operational state, not a credential, so it lives
 * in no-backup storage rather than behind the device key vault.
 */
object PushRegistrationRefreshIntentStore {
    private const val PREFS = "push_refresh_intent"
    private const val KEY_INSTANCE = "instance"
    private const val KEY_AT = "at"

    fun mark(
        context: Context,
        connectorInstance: String?,
        now: Long = System.currentTimeMillis(),
    ) {
        if (connectorInstance.isNullOrBlank()) return
        prefs(context)
            .edit()
            .putString(KEY_INSTANCE, connectorInstance)
            .putLong(KEY_AT, now)
            .apply()
    }

    fun loadInstance(context: Context): String? =
        prefs(context)
            .getString(KEY_INSTANCE, null)
            ?.takeIf { it.isNotBlank() }

    fun loadMarkedAt(context: Context): Long = prefs(context).getLong(KEY_AT, 0L)

    /**
     * Returns true when this callback is the echo of a rotation that is still
     * inside its window, and clears the intent so it can suppress only once.
     */
    fun consumeIfMatches(
        context: Context,
        callbackInstance: String?,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val suppressed =
            PushRegistrationRefreshIntentPolicy.suppressServerCleanup(
                storedInstance = loadInstance(context),
                storedAt = loadMarkedAt(context),
                callbackInstance = callbackInstance,
                now = now,
            )
        if (suppressed) clear(context)
        return suppressed
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
