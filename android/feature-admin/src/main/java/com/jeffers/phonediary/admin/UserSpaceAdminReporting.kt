package com.jeffers.phonediary.admin

import android.content.Context
import android.util.Log
import java.time.Instant

/**
 * The deactivation time that travels with the device-admin state.
 *
 * The platform answers "is the admin on" but not "when did it go off", and the app only
 * learns the answer when it asks. The receipt in [UserSpaceAdmin] records the deactivation
 * locally and exactly, but it is local by design — the server's event vocabulary is closed
 * and this card is reporting only — so nothing the parent can read has the time. This
 * object remembers what the phone last saw and stamps the transition the first time the
 * reporting path observes it.
 *
 * The timestamp is the observation time, not an inferred one: that is what the contract
 * asks for ("the deactivation the phone observed"), and it is honest when the phone was
 * off. The expedited sync the admin receiver runs on deactivation is what usually makes
 * this the deactivation time itself; a phone that was off until the next periodic sync
 * reports when it noticed, and says nothing it cannot support.
 *
 * The timestamp lives in its own preferences file on purpose. The receiver clears the
 * admin cache when it sees a deactivation, and a timestamp stored beside that cache would
 * be wiped by the very transition it records, which would turn a known deactivation into
 * an unknown one.
 *
 * Nothing here is allowed to fail the report. A phone that cannot read or write this state
 * must still send everything else, so a failure omits `device_admin` (the base report and
 * the other optional capabilities are unaffected) rather than sending a guess or throwing.
 */
object UserSpaceAdminReporting {
    private const val TAG = "PD_USER_SPACE_ADMIN_REPORT"
    private const val PREFS = "user_space_admin_report"

    /** The last platform state this process observed. false when nothing was ever seen active. */
    private const val KEY_OBSERVED_ACTIVE = "observed_active"

    /** ISO-8601 UTC deactivation, or null when the admin is active or was never observed active. */
    private const val KEY_DEACTIVATED_AT = "deactivated_at"

    /**
     * The facts to report, plus the deactivation time this process can stand behind.
     *
     * [deactivatedAt] is null while the admin is active and also when the phone never
     * observed it active: a phone that was off before the first observation has no time to
     * give, and the server accepts that for an inactive admin. Once the admin has been
     * observed active and is seen off, the timestamp is the observation of that transition
     * and stays until the admin is active again.
     */
    data class Snapshot(
        val isDeviceOwner: Boolean,
        val adminActive: Boolean,
        val hasPublishedPolicy: Boolean,
        val deactivatedAt: String?,
    )

    internal data class Observation(
        val active: Boolean,
        val deactivatedAt: String?,
    )

    /**
     * The state to store after observing [active], given what was stored before.
     *
     * Pure so the race and the lifetime of the timestamp are pinned without a device:
     * - active: the deactivation no longer describes the phone, so it is dropped.
     * - inactive, previously active: this is the transition; stamp it with the clock given.
     * - inactive, previously inactive: keep the last stamped deactivation (the phone may be
     *   off for days; the report should keep carrying the time, not lose it on the next poll).
     * - inactive, never observed active: null, because there is no transition to report.
     */
    internal fun nextObservation(
        previousActive: Boolean,
        previousDeactivatedAt: String?,
        active: Boolean,
        nowEpochMillis: Long,
    ): Observation {
        val deactivatedAt =
            when {
                active -> null
                previousActive -> Instant.ofEpochMilli(nowEpochMillis).toString()
                else -> previousDeactivatedAt
            }
        return Observation(active = active, deactivatedAt = deactivatedAt)
    }

    /**
     * Reads the platform and returns the reportable state, or null when it cannot be read.
     *
     * @param facts the three platform facts; injectable so the transition can be tested
     *   without a DevicePolicyManager. Defaults to [UserSpaceAdminOffer.read].
     *
     * The whole function is a "never fail the report" boundary: the platform and prefs can
     * fail in several ways, and every one of them means "omit the capability", not "throw".
     */
    @Suppress("TooGenericExceptionCaught")
    fun snapshot(
        context: Context,
        facts: (Context) -> UserSpaceAdminOffer.Facts = { UserSpaceAdminOffer.read(it) },
    ): Snapshot? {
        val app = context.applicationContext
        // Any failure from the facts supplier (a missing service, a policy store that will
        // not open) means "we cannot stand behind this state", not "report a guess".
        val current =
            try {
                facts(app)
            } catch (error: Exception) {
                Log.w(TAG, "could not read the device-admin facts; omitting the capability", error)
                return null
            }
        return try {
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val previousActive = prefs.getBoolean(KEY_OBSERVED_ACTIVE, false)
            val previousDeactivatedAt = prefs.getString(KEY_DEACTIVATED_AT, null)
            val observation =
                nextObservation(
                    previousActive = previousActive,
                    previousDeactivatedAt = previousDeactivatedAt,
                    active = current.adminActive,
                    nowEpochMillis = System.currentTimeMillis(),
                )
            if (observation.active != previousActive || observation.deactivatedAt != previousDeactivatedAt) {
                val editor = prefs.edit().putBoolean(KEY_OBSERVED_ACTIVE, observation.active)
                if (observation.deactivatedAt == null) {
                    editor.remove(KEY_DEACTIVATED_AT)
                } else {
                    editor.putString(KEY_DEACTIVATED_AT, observation.deactivatedAt)
                }
                editor.apply()
            }
            Snapshot(
                isDeviceOwner = current.isDeviceOwner,
                adminActive = current.adminActive,
                hasPublishedPolicy = current.hasPublishedPolicy,
                deactivatedAt = observation.deactivatedAt,
            )
        } catch (error: Exception) {
            // A report is not worth failing a sync over, and a wrong admin state is worse
            // than a missing one: the server keeps the last good row instead of storing a guess.
            Log.w(TAG, "could not record the device-admin state; omitting the capability", error)
            null
        }
    }
}
