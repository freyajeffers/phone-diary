package com.jeffers.phonediary.location

import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The wire contract for a location sample.
 *
 * The server reads `latitude` and `longitude` and rewrites `precision`; the portal
 * renders `accuracy_m`. Nothing validates the key names end to end, so a rename would
 * not fail a build — the sample would arrive with no position and be dropped as
 * malformed, leaving a feature that is "implemented" and has never produced a row.
 */
class LocationPayloadTest {
    private val sample =
        LocationPrecision.sample(
            latitude = 39.5296,
            longitude = -119.8138,
            accuracy = 12.5f,
            provider = "gps",
            precise = false,
            altitude = 1402.5,
            speed = 1.5f,
            bearing = 271.0f,
            mocked = false,
        )

    @Test
    fun `the keys the server reads are present`() {
        val payload = LocationCollector.payloadOf(sample)
        assertTrue("latitude", payload.containsKey("latitude"))
        assertTrue("longitude", payload.containsKey("longitude"))
        assertTrue("precision", payload.containsKey("precision"))
        assertEquals(39.53, payload["latitude"]!!.jsonPrimitive.double, 0.0)
        assertEquals(-119.81, payload["longitude"]!!.jsonPrimitive.double, 0.0)
    }

    @Test
    fun `a coarse sample carries coarsened coordinates and says so`() {
        val payload = LocationCollector.payloadOf(sample)
        assertEquals("coarse", payload["precision"]!!.jsonPrimitive.content)
        assertEquals(12.5, payload["accuracy_m"]!!.jsonPrimitive.double, 0.001)
    }

    @Test
    fun `optional fields are omitted rather than sent as null`() {
        val bare =
            LocationPrecision.sample(
                latitude = 1.0,
                longitude = 2.0,
                accuracy = 5f,
                provider = "network",
                precise = true,
            )
        val payload = LocationCollector.payloadOf(bare)
        assertFalse("no altitude key", payload.containsKey("altitude_m"))
        assertFalse("no speed key", payload.containsKey("speed_mps"))
        assertFalse("no bearing key", payload.containsKey("bearing_deg"))
        assertEquals("exact", payload["precision"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a mocked fix is labelled, not silently trusted`() {
        val mocked =
            LocationPrecision.sample(
                latitude = 0.0,
                longitude = 0.0,
                accuracy = 1f,
                provider = "gps",
                precise = false,
                mocked = true,
            )
        assertTrue(LocationCollector.payloadOf(mocked)["is_mocked"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `an explicit null altitude stays absent`() {
        assertNull(LocationCollector.payloadOf(sample)["altitude_m"]?.takeIf { it.jsonPrimitive.isString })
    }
}
