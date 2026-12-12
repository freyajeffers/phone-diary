package com.jeffers.phonediary.apps

import android.content.Context

/**
 * The packages this phone is holding for approval, and when each was caught.
 *
 * Local state, in the same `inventory` preferences the app list already uses, because it
 * describes this phone's own actions and nothing on the server is authoritative about
 * them: the portal learns the state from the inventory upload, and the phone must be able
 * to answer "is this one still suspended?" after a reboot with no network.
 *
 * Only the package name and an epoch. No label, no install source, no installer identity:
 * the portal gets the label from the inventory it already has, and an installer identity
 * would be a fact about a person who is not the child.
 */
class QuarantineStore(
    context: Context,
) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun packages(): Set<String> = prefs.getStringSet(KEY, emptySet()).orEmpty().toSet()

    fun caughtAt(packageName: String): Long = prefs.getLong("$PREFIX$packageName", 0L)

    fun isWaiting(packageName: String): Boolean = packageName in packages()

    /** Records a package and the moment it was caught; a repeat keeps the first moment. */
    fun markWaiting(
        packageName: String,
        at: Long = System.currentTimeMillis(),
    ) {
        // A StringSet from SharedPreferences must not be mutated in place, so the whole set
        // is copied, changed and written back.
        val next = packages().toMutableSet()
        if (!next.add(packageName)) return
        prefs
            .edit()
            .putStringSet(KEY, next)
            .putLong("$PREFIX$packageName", at)
            .apply()
    }

    fun clear(packageName: String) {
        val next = packages().toMutableSet()
        if (!next.remove(packageName)) return
        prefs
            .edit()
            .putStringSet(KEY, next)
            .remove("$PREFIX$packageName")
            .apply()
    }

    companion object {
        const val PREFS = "inventory"
        private const val KEY = "quarantine_pending"
        private const val PREFIX = "quarantine_at_"
    }
}
