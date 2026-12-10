package com.jeffers.phonediary.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.time.LocalTime

/**
 * Where the phone is, as the policy describes it: circles a parent drew, not a trail.
 *
 * A phone only stores the places a family named and the profile each one switches to. The
 * geofence transition happens on the device, and what leaves it is a label
 * ("School profile active"), never a latitude, a longitude or a distance. Even the
 * coordinates in this document are the family's own published places — they are the
 * policy, not a location history.
 */
data class LocationProfiles(
    val enabled: Boolean = false,
    val places: List<GeofencePlace> = emptyList(),
    val overlays: Map<PlaceProfile, ProfileOverlay> = emptyMap(),
) {
    /** The place whose circle contains [latitude]/[longitude], nearest first; null if none. */
    fun placeAt(
        latitude: Double,
        longitude: Double,
    ): GeofencePlace? =
        places
            .filter { place -> place.contains(latitude, longitude) }
            .minByOrNull { place -> place.distanceMeters(latitude, longitude) }

    fun overlayFor(profile: PlaceProfile?): ProfileOverlay? = profile?.let { overlays[it] }

    companion object {
        /** Bounds every consumer can rely on, mirrored by the server's policy validation. */
        const val MAX_PLACES: Int = 12
        const val MIN_RADIUS_METERS: Float = 100f
        const val MAX_RADIUS_METERS: Float = 5_000f

        fun fromElement(element: JsonElement?): LocationProfiles {
            val root = element as? JsonObject ?: return LocationProfiles()
            val enabled = root.boolean("enabled") == true
            val places =
                (root["places"] as? JsonArray)
                    .orEmpty()
                    .mapNotNull { row -> place(row as? JsonObject) }
                    .distinctBy(GeofencePlace::id)
                    .take(MAX_PLACES)
            val overlays =
                (root["overlays"] as? JsonObject)
                    .orEmpty()
                    .mapNotNull { (key, value) ->
                        val profile = PlaceProfile.fromWire(key) ?: return@mapNotNull null
                        val overlay = ProfileOverlay.fromElement(value as? JsonObject) ?: return@mapNotNull null
                        profile to overlay
                    }.toMap()
            return LocationProfiles(enabled = enabled && places.isNotEmpty(), places = places, overlays = overlays)
        }

        private fun place(row: JsonObject?): GeofencePlace? {
            if (row == null) return null
            val id = row.string("id")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 32 } ?: return null
            val profile = PlaceProfile.fromWire(row.string("profile")) ?: return null
            val latitude = row.number("lat")?.takeIf { it in -90.0..90.0 } ?: return null
            val longitude = row.number("lon")?.takeIf { it in -180.0..180.0 } ?: return null
            val radius = row.number("radius_m")?.toFloat() ?: return null
            val bounded = radius.coerceIn(MIN_RADIUS_METERS, MAX_RADIUS_METERS)
            val rawLabel = row.string("label")?.trim()
            val label = rawLabel?.take(40).orEmpty()
            return GeofencePlace(
                id = id,
                label = label.ifEmpty { id },
                latitude = latitude,
                longitude = longitude,
                radiusMeters = bounded,
                profile = profile,
            )
        }

        private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

        private fun JsonObject.number(key: String): Double? = string(key)?.trim()?.toDoubleOrNull()

        private fun JsonObject.boolean(key: String): Boolean? =
            when (string(key)?.lowercase()) {
                "true" -> true
                "false" -> false
                else -> null
            }
    }
}

/** The three overlays a family can define; a place switches to exactly one. */
enum class PlaceProfile(
    val wire: String,
    val label: String,
) {
    HOME("home", "Home profile"),
    SCHOOL("school", "School profile"),
    TRAVEL("travel", "Travel profile"),
    ;

    companion object {
        fun fromWire(value: String?): PlaceProfile? = entries.firstOrNull { it.wire == value?.trim() }
    }
}

/** One place, as a circle the platform's geofence API can register without polling. */
data class GeofencePlace(
    val id: String,
    val label: String,
    val latitude: Double,
    val longitude: Double,
    val radiusMeters: Float,
    val profile: PlaceProfile,
) {
    fun distanceMeters(
        otherLatitude: Double,
        otherLongitude: Double,
    ): Double = haversine(latitude, longitude, otherLatitude, otherLongitude)

    fun contains(
        otherLatitude: Double,
        otherLongitude: Double,
    ): Boolean = distanceMeters(otherLatitude, otherLongitude) <= radiusMeters

    companion object {
        private const val EARTH_RADIUS_METERS = 6_371_000.0

        /** Great-circle distance; accurate enough for a circle measured in hundreds of metres. */
        fun haversine(
            latitude: Double,
            longitude: Double,
            otherLatitude: Double,
            otherLongitude: Double,
        ): Double {
            val lat1 = Math.toRadians(latitude)
            val lat2 = Math.toRadians(otherLatitude)
            val deltaLat = lat2 - lat1
            val deltaLon = Math.toRadians(otherLongitude - longitude)
            val a =
                Math.sin(deltaLat / 2) * Math.sin(deltaLat / 2) +
                    Math.cos(lat1) * Math.cos(lat2) * Math.sin(deltaLon / 2) * Math.sin(deltaLon / 2)
            return 2 * EARTH_RADIUS_METERS * Math.asin(Math.sqrt(a.coerceIn(0.0, 1.0)))
        }
    }
}

/**
 * What a place changes about the ordinary rules.
 *
 * Every field is optional and a null means "leave the base policy alone". An overlay that
 * set bedtime but not focus must not silently switch Focus Mode off, which is why these
 * are nullable rather than defaulted.
 */
data class ProfileOverlay(
    val bedtime: ManagedDevicePolicy.DailyWindow?,
    val focus: Boolean?,
    val focusPackages: Set<String>,
) {
    companion object {
        fun fromElement(element: JsonObject?): ProfileOverlay? {
            if (element == null) return null
            val bedtime = element["bedtime"] as? JsonObject
            val focus = element["focus"]
            return ProfileOverlay(
                bedtime =
                    bedtime?.let { window ->
                        window.dailyWindow("start", "end")
                    },
                focus =
                    when (focus) {
                        is JsonPrimitive -> focus.booleanOrNull()
                        is JsonObject -> (focus["enabled"] as? JsonPrimitive)?.booleanOrNull()
                        else -> null
                    },
                focusPackages = packagesOf(element, focus),
            )
        }

        private fun packagesOf(
            element: JsonObject,
            focus: JsonElement?,
        ): Set<String> {
            val sources =
                listOfNotNull(
                    element["focus_packages"] as? JsonArray,
                    (focus as? JsonObject)?.get("packages") as? JsonArray,
                )
            return sources
                .flatMap { rows -> rows.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() } }
                .filter(::looksLikePackage)
                .toSet()
        }

        private fun JsonObject.dailyWindow(
            startKey: String,
            endKey: String,
        ): ManagedDevicePolicy.DailyWindow? {
            val start = (this[startKey] as? JsonPrimitive)?.contentOrNull?.let { clock(it) } ?: return null
            val end = (this[endKey] as? JsonPrimitive)?.contentOrNull?.let { clock(it) } ?: return null
            return if (start == end) null else ManagedDevicePolicy.DailyWindow(start, end)
        }

        private fun clock(value: String): LocalTime? = runCatching { LocalTime.parse(value.trim()) }.getOrNull()

        private fun JsonPrimitive.booleanOrNull(): Boolean? =
            when (contentOrNull?.trim()?.lowercase()) {
                "true" -> true
                "false" -> false
                else -> null
            }

        private fun looksLikePackage(value: String): Boolean {
            val pattern = Regex("[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)+")
            return pattern.matches(value)
        }
    }
}
