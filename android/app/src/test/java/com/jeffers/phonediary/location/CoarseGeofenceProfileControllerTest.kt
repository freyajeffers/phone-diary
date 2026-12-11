package com.jeffers.phonediary.location

import com.jeffers.phonediary.data.GeofencePlace
import com.jeffers.phonediary.data.LocationProfiles
import com.jeffers.phonediary.data.ManagedDevicePolicy
import com.jeffers.phonediary.data.PlaceProfile
import com.jeffers.phonediary.device.LocationAccess
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoarseGeofenceProfileControllerTest {
    private val school = GeofencePlace("school", "School", 39.5400, -119.8200, 400f, PlaceProfile.SCHOOL)
    private val home = GeofencePlace("home", "Home", 39.5296, -119.8138, 250f, PlaceProfile.HOME)

    private fun policy(enabled: Boolean = true): ManagedDevicePolicy =
        ManagedDevicePolicy(
            locationProfiles = LocationProfiles(enabled = enabled, places = listOf(home, school)),
        )

    private fun access(
        permitted: Boolean = true,
        precise: Boolean = false,
        masterSwitchOn: Boolean = true,
    ) = LocationAccess(permitted = permitted, precise = precise, masterSwitchOn = masterSwitchOn, backgroundGranted = false)

    @Test
    fun `profiles that the policy did not enable register nothing`() {
        val decision = PlaceProfileDecision.decide(policy(enabled = false), access(), consented = true)
        assertEquals(GeofenceMode.OFF, decision.mode)
        assertTrue(decision.reason.contains("not enabled"))
    }

    @Test
    fun `a device that has not consented registers nothing, however the policy reads`() {
        val decision = PlaceProfileDecision.decide(policy(), access(precise = true), consented = false)
        assertEquals(GeofenceMode.OFF, decision.mode)
        assertTrue(decision.reason.contains("consent"))
    }

    @Test
    fun `no location permission registers nothing`() {
        val decision = PlaceProfileDecision.decide(policy(), access(permitted = false), consented = true)
        assertEquals(GeofenceMode.OFF, decision.mode)
        assertEquals("Location permission is not granted.", decision.reason)
    }

    @Test
    fun `the phone's own Location switch being off is its own refusal`() {
        val decision = PlaceProfileDecision.decide(policy(), access(masterSwitchOn = false), consented = true)
        assertEquals(GeofenceMode.OFF, decision.mode)
        assertTrue(decision.reason.contains("Location switch"))
    }

    @Test
    fun `approximate permission samples at boundaries rather than streaming`() {
        val decision = PlaceProfileDecision.decide(policy(), access(precise = false), consented = true)
        assertEquals(GeofenceMode.BOUNDARY_SAMPLE, decision.mode)
        assertTrue(decision.active)
    }

    @Test
    fun `precise permission lets the platform watch the circle`() {
        val decision = PlaceProfileDecision.decide(policy(), access(precise = true), consented = true)
        assertEquals(GeofenceMode.PROXIMITY, decision.mode)
        assertEquals(2, decision.places.size)
    }

    @Test
    fun `a position inside a circle resolves to its place`() {
        val place = PlaceProfileDecision.placeAt(listOf(home, school), 39.5401, -119.8201)
        assertEquals("school", place?.id)
    }

    @Test
    fun `a position between places resolves to nothing`() {
        assertNull(PlaceProfileDecision.placeAt(listOf(home, school), 39.0, -119.0))
    }

    @Test
    fun `the nearer of two overlapping circles wins`() {
        val wide = school.copy(id = "wide", latitude = 39.5600, radiusMeters = 5_000f)
        val place = PlaceProfileDecision.placeAt(listOf(wide, school), 39.5401, -119.8200)
        assertEquals("school", place?.id)
    }

    @Test
    fun `a missing fix resolves to nothing rather than to home`() {
        assertNull(PlaceProfileDecision.placeAt(listOf(home, school), null, null))
    }

    @Test
    fun `the parser bounds what a policy can make the phone register`() {
        val parsed =
            LocationProfiles.fromElement(
                Json.parseToJsonElement(
                    """{"enabled":true,"places":[
                       {"id":"home","label":"Home","lat":39.5,"lon":-119.8,"radius_m":50,"profile":"home"},
                       {"id":"school","label":"School","lat":39.54,"lon":-119.82,"radius_m":9000,"profile":"school"},
                       {"id":"bad-profile","lat":39.5,"lon":-119.8,"radius_m":300,"profile":"grandma"},
                       {"id":"off-planet","lat":120,"lon":-119.8,"radius_m":300,"profile":"home"}
                     ]}""",
                ),
            )
        assertEquals(listOf("home", "school"), parsed.places.map(GeofencePlace::id))
        // A radius outside the platform's useful range is clamped, not dropped.
        assertEquals(100f, parsed.places[0].radiusMeters)
        assertEquals(5_000f, parsed.places[1].radiusMeters)
    }

    @Test
    fun `profiles with no places are off even when the policy says enabled`() {
        val parsed = LocationProfiles.fromElement(Json.parseToJsonElement("""{"enabled":true,"places":[]}"""))
        assertEquals(false, parsed.enabled)
    }

    @Test
    fun `an overlay carries only the fields it wrote`() {
        val parsed =
            LocationProfiles.fromElement(
                Json.parseToJsonElement(
                    """{"enabled":true,"places":[
                       {"id":"home","lat":39.5,"lon":-119.8,"radius_m":300,"profile":"home"}],
                       "overlays":{"home":{"bedtime":{"start":"20:30","end":"07:00"}}}}""",
                ),
            )
        val overlay = parsed.overlays[PlaceProfile.HOME]
        assertEquals(java.time.LocalTime.of(20, 30), overlay?.bedtime?.start)
        // No focus opinion was written, so the base focus is left alone.
        assertNull(overlay?.focus)
        assertTrue(overlay?.focusPackages?.isEmpty() == true)
    }
}
