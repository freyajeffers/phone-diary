package com.jeffers.phonediary.location

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The coarsening rule has to match the server's, or the shape of the data would
 * reveal which device had consent: a locally-rounded sample and a
 * server-rounded one must be indistinguishable.
 */
class LocationPrecisionTest {

    @Test
    fun `coarsening rounds to two decimals, about a kilometre`() {
        assertEquals(39.53, LocationPrecision.coarsen(39.529633), 1e-9)
        assertEquals(-119.81, LocationPrecision.coarsen(-119.813803), 1e-9)
        assertEquals(0.0, LocationPrecision.coarsen(0.0), 1e-9)
    }

    @Test
    fun `a sample without precise consent is marked coarse and carries no exact value`() {
        val sample = LocationPrecision.sample(39.529633, -119.813803, 12f, "gps", precise = false)

        assertEquals("coarse", sample.precision)
        assertEquals(39.53, sample.latitude, 1e-9)
        assertEquals(-119.81, sample.longitude, 1e-9)
        // Accuracy and provider survive: "coarse, 12 m" is more useful than
        // "coarse, unknown".
        assertEquals(12f, sample.accuracyMetres, 1e-6f)
        assertEquals("gps", sample.provider)
    }

    @Test
    fun `a sample with precise consent keeps the coordinates`() {
        val sample = LocationPrecision.sample(39.529633, -119.813803, 12f, "gps", precise = true)

        assertEquals("exact", sample.precision)
        assertEquals(39.529633, sample.latitude, 1e-9)
        assertEquals(-119.813803, sample.longitude, 1e-9)
    }
}
