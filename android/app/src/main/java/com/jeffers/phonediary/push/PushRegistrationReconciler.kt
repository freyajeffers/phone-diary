package com.jeffers.phonediary.push

import android.content.Context
import android.util.Log
import com.jeffers.phonediary.data.DeviceStore
import org.unifiedpush.android.connector.UnifiedPush

/**
 * Re-asserts the existing connector registration on the normal sync cadence.
 *
 * A distributor can drop a registration without telling anyone: no
 * [UnifiedPushService.onUnregistered], no local state change. The app then holds
 * an endpoint that no longer routes, and nothing in the normal path notices.
 *
 * Re-asserting the *same* connector instance is how that condition is detected.
 * If the distributor still holds the registration it answers with the endpoint
 * it already issued; if it dropped it, it issues a new one and the connector
 * callback re-registers it. Deliberately not a new instance: a rotation would
 * churn generations and invite the very duplicate-endpoint problem this is
 * meant to prevent.
 */
object PushRegistrationReconciler {
    private const val TAG = "PD_PUSH_RECONCILE"
    private const val PREFS = "push_reconcile"
    private const val KEY_LAST_ATTEMPT = "last_attempt_at"

    /** Matches WorkManager's floor for periodic work, and the shortest sync policy. */
    const val INTERVAL_MS: Long = 15L * 60L * 1000L

    fun shouldAttempt(
        lastAttemptAt: Long,
        now: Long,
    ): Boolean {
        if (lastAttemptAt <= 0L) return true
        if (now < lastAttemptAt) return true
        return now - lastAttemptAt >= INTERVAL_MS
    }

    /**
     * Runs at most once per [INTERVAL_MS]. Safe to call from every sync: it is a
     * local preference read when the window has not elapsed, and one broadcast
     * to the distributor when it has.
     */
    fun reconcileIfDue(
        context: Context,
        now: Long = System.currentTimeMillis(),
    ) {
        val appContext = context.applicationContext
        runCatching {
            val prefs = prefs(appContext)
            val last = prefs.getLong(KEY_LAST_ATTEMPT, 0L)
            if (!shouldAttempt(last, now)) {
                Log.i(TAG, "reconciliation not due yet")
                return
            }
            prefs.edit().putLong(KEY_LAST_ATTEMPT, now).apply()
            reconcile(appContext)
        }.onFailure { error ->
            Log.w(TAG, "Could not reconcile the push registration", error)
        }
    }

    private fun reconcile(context: Context) {
        val current = PushEndpointStore.load(context)
        if (current == null) {
            // Nothing saved: this is a first registration, not a reconciliation.
            Log.i(TAG, "no stored endpoint; starting a first registration")
            UnifiedPushRegistrar.registerIfAvailable(context)
            return
        }
        // Re-assert whatever generation is saved, including one whose replacement
        // has not arrived yet: the distributor re-creates a dropped registration
        // and answers with an endpoint, which is the recovery this exists for.
        reassert(context, current.connectorInstance)
    }

    /**
     * Re-sends a registration for a connector instance that is already saved.
     *
     * A distributor that still holds the registration answers with the endpoint
     * it already issued, so this is idempotent; one that dropped it silently
     * issues a new endpoint and the normal connector callback takes over. The
     * instance id is reused on purpose — a fresh id creates a second generation.
     */
    private fun reassert(
        context: Context,
        connectorInstance: String?,
    ) {
        if (connectorInstance.isNullOrBlank()) return
        if (DeviceStore(context).load() == null) return
        if (UnifiedPush.getSavedDistributor(context).isNullOrBlank()) {
            Log.i(TAG, "no distributor saved; nothing to re-assert")
            return
        }
        UnifiedPush.register(context, connectorInstance)
        Log.i(TAG, "re-asserted the saved connector registration")
    }

    /** Test and diagnostics hook: forget the throttle window. */
    fun clearThrottle(context: Context) {
        prefs(context.applicationContext).edit().clear().apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
