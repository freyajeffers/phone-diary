package com.jeffers.phonediary.location

import com.jeffers.phonediary.data.GeofencePlace
import com.jeffers.phonediary.data.LocationProfiles
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.device.LocationAccess

/**
 * How a phone watches for a named place without following the child around.
 *
 * There are exactly two ways this can work on a device that ships without Google Play
 * Services, and both are coarse. When the family granted precise location the platform
 * proximity API can hold a circle and wake us on the edge of it — no stream, no polling.
 * When only approximate location was granted the platform refuses those alerts, so the app
 * reads a single last-known coarse fix at the moments it already wakes for policy work (a
 * schedule boundary, a sync, the phone being picked up) and compares it with the circles
 * the family drew. Either way there is no location *stream*, and nothing leaves the phone
 * except a profile name.
 */
enum class GeofenceMode {
    /** Profiles are off, unconsented, or the phone has no permission to look. */
    OFF,

    /** Precise location granted: the platform watches the circle's edge for us. */
    PROXIMITY,

    /** Approximate location only: compare one coarse fix when the guard already wakes. */
    BOUNDARY_SAMPLE,
}

/**
 * What the controller is allowed to do, and why.
 *
 * [reason] is written for the settings screen: a parent who turned the toggle on and got
 * nothing needs to be told which of the four preconditions is missing, not shown "off".
 */
data class GeofenceDecision(
    val mode: GeofenceMode,
    val places: List<GeofencePlace> = emptyList(),
    val reason: String = "",
) {
    val active: Boolean get() = mode != GeofenceMode.OFF
}

/**
 * The two questions that can be answered without the platform.
 *
 * Both are pure so the consent gates and the circle arithmetic can be asserted on a JVM:
 * a unit test that needs a device to prove "no consent means no registration" is a test
 * that never runs in CI.
 */
object PlaceProfileDecision {
    /**
     * Decide what may run, from the policy, the consent, and what Android allows.
     *
     * The four refusals are ordered by who can fix them: a policy that never asked, a
     * device that never agreed, a permission that was wiped, and a switch somebody turned
     * off in Quick Settings.
     */
    fun decide(
        policy: ManagedDevicePolicy,
        access: LocationAccess,
        consented: Boolean,
    ): GeofenceDecision {
        val profiles: LocationProfiles = policy.locationProfiles
        if (!profiles.enabled) {
            return GeofenceDecision(GeofenceMode.OFF, reason = "Place profiles are not enabled in this policy.")
        }
        if (profiles.places.isEmpty()) {
            return GeofenceDecision(GeofenceMode.OFF, reason = "No places have been added yet.")
        }
        if (!consented) {
            return GeofenceDecision(
                GeofenceMode.OFF,
                reason = "Coarse location consent has not been given on the phone.",
            )
        }
        if (!access.permitted) {
            return GeofenceDecision(GeofenceMode.OFF, reason = "Location permission is not granted.")
        }
        if (!access.masterSwitchOn) {
            return GeofenceDecision(GeofenceMode.OFF, reason = "The phone's Location switch is off.")
        }
        val mode = if (access.precise) GeofenceMode.PROXIMITY else GeofenceMode.BOUNDARY_SAMPLE
        return GeofenceDecision(mode = mode, places = profiles.places)
    }

    /**
     * The place containing a reported position, nearest first.
     *
     * The coordinates are used here and nowhere else: the caller writes the place's
     * profile to the receipt, never the fix.
     */
    fun placeAt(
        places: List<GeofencePlace>,
        latitude: Double?,
        longitude: Double?,
    ): GeofencePlace? {
        if (latitude == null || longitude == null) return null
        val inside = places.filter { place -> place.contains(latitude, longitude) }
        return inside.minByOrNull { place -> place.distanceMeters(latitude, longitude) }
    }
}
