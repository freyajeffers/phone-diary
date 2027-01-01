package com.jeffers.phonediary.location

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.location.LocationManager
import com.jeffers.phonediary.admin.DeviceOwnerScheduleCoordinator
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.guard.ProfileState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Turns a place transition into a profile, and nothing else.
 *
 * The platform says "the phone crossed this circle". The receiver stores the policy's
 * place id, records the profile name in the child's own receipt, and asks the schedule
 * coordinator to re-arm its boundary — because a school profile's focus window is a
 * different boundary from the one bedtime set. No coordinate is read, stored or sent.
 */
class PlaceGeofenceReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action != CoarseGeofenceProfileController.ACTION_GEOFENCE) return
        val placeId = intent.getStringExtra(CoarseGeofenceProfileController.EXTRA_PLACE_ID)
        val inside = intent.getBooleanExtra(LocationManager.KEY_PROXIMITY_ENTERING, true)
        val appContext = context.applicationContext
        val pending = runCatching { goAsync() }.getOrNull()
        RECEIVER_SCOPE.launch {
            try {
                apply(appContext, placeId, inside)
            } finally {
                runCatching { pending?.finish() }
            }
        }
    }

    private fun apply(
        context: Context,
        placeId: String?,
        inside: Boolean,
    ) {
        val policy =
            PolicyStore(context).load()?.let { stored -> ManagedDevicePolicy.fromBody(stored.body) }
                ?: return
        val state = ProfileState(context)
        val place = policy.locationProfiles.places.firstOrNull { candidate -> candidate.id == placeId }
        if (place == null) return
        if (!inside) {
            // Leaving a place is not the same as arriving at another one: between home and
            // school there is no profile, and inventing one would apply school rules on the
            // bus. The next entry sets it again.
            if (state.placeId() == place.id) state.setPlace(null)
            DeviceOwnerScheduleCoordinator.schedule(context, policy)
            return
        }
        state.setPlace(place.id)
        CoarseGeofenceProfileController.recordSwitch(context, place.profile)
        DeviceOwnerScheduleCoordinator.schedule(context, policy)
    }

    companion object {
        private val RECEIVER_SCOPE = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
