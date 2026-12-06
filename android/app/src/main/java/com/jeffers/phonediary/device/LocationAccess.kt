package com.jeffers.phonediary.device

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import androidx.core.content.ContextCompat

/**
 * What Android currently lets this app do with location — three separate questions that
 * used to be answered as one.
 *
 * The app only asked "is the permission granted?". That is the wrong question in two of
 * the three states a parent can actually be in:
 *
 * - the permission is granted but the phone's Location switch is off, so every read is
 *   refused while the app's own screen says location is allowed;
 * - the permission is granted and the switch is on, but only "while using the app", so a
 *   sync that runs with the app closed gets no position at all — the silent gap a parent
 *   reads as "nothing happened today".
 *
 * Reporting them apart lets the portal name the fix: the switch is in the phone's quick
 * settings, the background grant is in the app's permission page, and the permission
 * itself is a prompt. One sentence for all three sent the parent to the wrong screen.
 *
 * The states are the server's closed vocabulary (`granted`, `denied`, `limited`,
 * `unavailable`), so nothing here needs a contract change to be understood.
 */
data class LocationAccess(
    /** Coarse or fine location granted — what the app's own prompt asks for. */
    val permitted: Boolean,
    /** Fine location granted; precise samples need it. */
    val precise: Boolean,
    /** Whether the Location master switch is on for the whole phone. */
    val masterSwitchOn: Boolean,
    /** Whether the app may read a position while it is not in the foreground. */
    val backgroundGranted: Boolean,
) {
    /** `denied` = no permission, `unavailable` = switch off, `granted` = can read a fix. */
    val locationState: String = stateOf(permitted)

    val preciseState: String = stateOf(precise)

    /**
     * The background grant on its own, reported as its own fact.
     *
     * It is deliberately not folded into [locationState]: collection works without it
     * (while the app is open), the consent gate treats `granted` as "this category may
     * be enabled", and `limited` there would block a family from ever turning location
     * collection on over a limitation they can fix in the phone's settings instead.
     */
    val backgroundState: String = if (backgroundGranted) GRANTED else DENIED

    private fun stateOf(granted: Boolean): String =
        when {
            !granted -> DENIED
            !masterSwitchOn -> UNAVAILABLE
            else -> GRANTED
        }

    companion object {
        const val GRANTED = "granted"
        const val DENIED = "denied"
        const val UNAVAILABLE = "unavailable"

        /**
         * Reads the four answers from the platform.
         *
         * A null [LocationManager] reads as "switch off" rather than "unknown": the one
         * thing this type must never do is claim collection will work on a phone that
         * did not answer.
         */
        fun read(context: Context): LocationAccess {
            val coarse = granted(context, Manifest.permission.ACCESS_COARSE_LOCATION)
            val fine = granted(context, Manifest.permission.ACCESS_FINE_LOCATION)
            return LocationAccess(
                permitted = coarse || fine,
                precise = fine,
                masterSwitchOn = masterSwitchOn(context),
                backgroundGranted = granted(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION),
            )
        }

        private fun granted(
            context: Context,
            permission: String,
        ): Boolean = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

        private fun masterSwitchOn(context: Context): Boolean =
            (context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager)
                ?.isLocationEnabled
                ?: false
    }
}
