package com.jeffers.phonediary.apps

import android.content.Intent

/**
 * What a package broadcast means, if anything.
 *
 * An update arrives as three broadcasts: the old copy is removed with `EXTRA_REPLACING`,
 * the new copy is added with the same flag, and then `ACTION_PACKAGE_REPLACED` names the
 * pair. Recording all three would put two `APP_UPDATED` rows in a parent's timeline for
 * one update and one `APP_UNINSTALLED` for an app that never left. The replacing halves
 * are therefore dropped here rather than filtered later, so exactly one event survives.
 *
 * Pure and separate from the receiver: the decision is the whole bug, and a broadcast
 * cannot be delivered on a JVM test.
 */
internal object AppBroadcast {
    /** The three things worth recording, named as the server's event types. */
    enum class Kind(
        val eventType: String,
    ) {
        INSTALLED("APP_INSTALLED"),
        UPDATED("APP_UPDATED"),
        UNINSTALLED("APP_UNINSTALLED"),
    }

    /**
     * @param action the broadcast's action, or `null` for an intent that carried none.
     * @param replacing `Intent.EXTRA_REPLACING` — true for a removal or addition that is
     *        half of a package replacement.
     * @return what to record, or `null` when this broadcast is not a fact on its own.
     */
    fun kindOf(
        action: String?,
        replacing: Boolean,
    ): Kind? =
        when (action) {
            Intent.ACTION_PACKAGE_ADDED -> if (replacing) null else Kind.INSTALLED
            Intent.ACTION_PACKAGE_REPLACED -> Kind.UPDATED
            Intent.ACTION_PACKAGE_REMOVED -> if (replacing) null else Kind.UNINSTALLED
            else -> null
        }
}
