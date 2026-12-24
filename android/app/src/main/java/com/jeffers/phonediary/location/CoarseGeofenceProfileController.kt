package com.jeffers.phonediary.location

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.os.Build
import com.jeffers.phonediary.consent.ConsentPreferences
import com.jeffers.phonediary.data.CaptureLog
import com.jeffers.phonediary.data.GeofencePlace
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PlaceProfile
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.device.LocationAccess

/**
 * Opt-in switching between Home, School and Travel rule overlays.
 *
 * Registration is the only thing this object does: what may be registered is decided by
 * [PlaceProfileDecision], and what a transition means is decided by the guard. A failure
 * to register is recorded and never thrown, because a phone that cannot watch a circle
 * must keep enforcing limits.
 */
object CoarseGeofenceProfileController {
    const val ACTION_GEOFENCE = "com.jeffers.phonediary.action.PLACE_GEOFENCE"
    const val EXTRA_PLACE_ID = "com.jeffers.phonediary.extra.PLACE_ID"
    private const val REQUEST_BASE = 4_200
    private const val PROXIMITY_TIMEOUT_MS = -1L
    private const val CATEGORY = "location_coarse"

    /**
     * Read the stored policy and consent, then register or clear.
     *
     * Called when a policy revision is applied: a place added in the portal must arm a
     * circle without the parent having to open the app, and a place removed must disarm
     * one.
     */
    fun reconcile(context: Context) {
        val stored = PolicyStore(context).load() ?: return clear(context)
        val policy = ManagedDevicePolicy.fromBody(stored.body)
        val consented = ConsentPreferences(context).categoryOptedIn(CATEGORY)
        val decision = PlaceProfileDecision.decide(policy, LocationAccess.read(context), consented)
        val armed = RegisteredPlaces(context)
        val previous = policy.locationProfiles.places.filter { place -> place.id in armed.ids() }
        clear(context, previous)
        if (decision.mode == GeofenceMode.PROXIMITY) register(context, decision.places)
        armed.remember(if (decision.mode == GeofenceMode.PROXIMITY) decision.places else emptyList())
    }

    /** Remove every circle this app remembers registering. */
    fun clear(context: Context) {
        val armed = RegisteredPlaces(context)
        val ids = armed.ids()
        if (ids.isEmpty()) return
        val manager = context.getSystemService(LocationManager::class.java) ?: return
        ids.forEach { id -> cancel(context, manager, id) }
        armed.remember(emptyList())
    }

    /**
     * One coarse read, for the approximate-location path.
     *
     * `getLastKnownLocation` never starts a fix: it returns what the platform already has,
     * or null. That is the difference between "the phone noticed where it is when it woke
     * up" and "the phone followed the child".
     */
    fun sampleOnce(
        context: Context,
        decision: GeofenceDecision,
    ): GeofencePlace? {
        if (!decision.active) return null
        val manager = context.getSystemService(LocationManager::class.java) ?: return null
        if (!manager.hasProvider(LocationManager.NETWORK_PROVIDER)) return null
        val provider = LocationManager.NETWORK_PROVIDER
        val last = lastKnown(manager, provider) ?: return null
        return PlaceProfileDecision.placeAt(decision.places, last.latitude, last.longitude)
    }

    /** Record a transition as a label. Deliberately takes no coordinates. */
    fun recordSwitch(
        context: Context,
        profile: PlaceProfile?,
    ) {
        val label = profile?.label ?: return
        CaptureLog.forContext(context).record("PROFILE_SWITCHED", label)
    }

    private fun register(
        context: Context,
        places: List<GeofencePlace>,
    ) {
        val manager = context.getSystemService(LocationManager::class.java) ?: return
        val registered = places.count { place -> addProximity(context, manager, place) }
        if (registered < places.size) {
            CaptureLog.forContext(context).record(
                "GEOFENCE_REGISTRATION_PARTIAL",
                "$registered of ${places.size} places registered",
            )
        }
    }

    private fun clear(
        context: Context,
        places: List<GeofencePlace>,
    ) {
        val manager = context.getSystemService(LocationManager::class.java) ?: return
        places.forEach { place -> cancel(context, manager, place.id) }
    }

    /**
     * The last position the platform already has, or null.
     *
     * The permission decision belongs to [PlaceProfileDecision.decide], which every caller
     * runs first; the suppression is about that ordering, not about skipping the check.
     */
    @SuppressLint("MissingPermission")
    private fun lastKnown(
        manager: LocationManager,
        provider: String,
    ): Location? = runCatching { manager.getLastKnownLocation(provider) }.getOrNull()

    @SuppressLint("MissingPermission")
    private fun addProximity(
        context: Context,
        manager: LocationManager,
        place: GeofencePlace,
    ): Boolean =
        runCatching {
            manager.addProximityAlert(
                place.latitude,
                place.longitude,
                place.radiusMeters,
                PROXIMITY_TIMEOUT_MS,
                proximityIntent(context, place.id),
            )
            true
        }.getOrElse { error -> onRegistrationFailure(context, error) }

    private fun cancel(
        context: Context,
        manager: LocationManager,
        placeId: String,
    ) {
        runCatching { manager.removeProximityAlert(proximityIntent(context, placeId)) }
    }

    private fun onRegistrationFailure(
        context: Context,
        error: Throwable,
    ): Boolean {
        CaptureLog.forContext(context).record("GEOFENCE_REGISTRATION_FAILED", error.javaClass.simpleName)
        return false
    }

    private fun proximityIntent(
        context: Context,
        placeId: String,
    ): PendingIntent {
        val flags =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
        val intent =
            Intent(context, PlaceGeofenceReceiver::class.java)
                .setAction(ACTION_GEOFENCE)
                .putExtra(EXTRA_PLACE_ID, placeId)
        return PendingIntent.getBroadcast(context, REQUEST_BASE + placeId.hashCode(), intent, flags)
    }
}

/**
 * The place ids this app currently has armed.
 *
 * Kept only so the right PendingIntents can be cancelled: a geofence is matched by its
 * PendingIntent, and a single shared request code would leave every other circle armed.
 */
internal class RegisteredPlaces(
    context: Context,
) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun ids(): Set<String> = prefs.getStringSet(KEY_REGISTERED, emptySet()).orEmpty()

    fun remember(places: List<GeofencePlace>) {
        prefs.edit().putStringSet(KEY_REGISTERED, places.map(GeofencePlace::id).toSet()).apply()
    }

    private companion object {
        const val PREFS = "profile_geofences"
        const val KEY_REGISTERED = "registered_ids"
    }
}
