package com.jeffers.phonediary.device

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The exact payload the phone posts. The server refuses an unknown capability name with
 * PT400, which fails the whole report — so one typo would stop every capability being
 * reported, and the parent's page would go back to silence.
 */
class CapabilityReporterTest {
    @Test
    fun `every capability the portal understands is reported`() {
        val names =
            CapabilityReporter
                .describe(true, true, true, true)
                .map { it.jsonObject["capability"]!!.jsonPrimitive.content }
        assertEquals(
            listOf(
                "location",
                "usage_access",
                "notification_access",
                "accessibility",
                // Added with the RPC's key list: the portal cannot say a phone is managed
                // without being told.
                "device_owner",
            ),
            names,
        )
    }

    @Test
    fun `each capability carries a state the server accepts`() {
        val granted =
            CapabilityReporter
                .describe(true, true, true, true, deviceOwner = true)
                .map { it.jsonObject["state"]!!.jsonPrimitive.content }
                .toSet()
        assertEquals(setOf("granted"), granted)

        val denied =
            CapabilityReporter
                .describe(false, false, false, false, deviceOwner = false)
                .map { it.jsonObject["state"]!!.jsonPrimitive.content }
                .toSet()
        assertEquals(setOf("denied"), denied)
    }

    @Test
    fun `a mixed phone reports each capability on its own`() {
        val reported =
            CapabilityReporter
                .describe(true, false, false, true)
                .associate {
                    val obj = it.jsonObject
                    obj["capability"]!!.jsonPrimitive.content to obj["state"]!!.jsonPrimitive.content
                }
        assertEquals(
            mapOf(
                "location" to "granted",
                "usage_access" to "denied",
                "notification_access" to "denied",
                "accessibility" to "granted",
                "device_owner" to "denied",
            ),
            reported,
        )
    }

    @Test
    fun `ownership travels with the other capabilities`() {
        // The server refuses unknown keys, so this one had to be added in the same change as
        // the RPC's list; otherwise the portal could never learn a phone is managed.
        val owned = CapabilityReporter.describe(true, true, true, true, deviceOwner = true).toString()
        assertTrue(owned.contains("device_owner"))
        assertTrue(owned.contains("granted"))

        val notOwned = CapabilityReporter.describe(true, true, true, true).toString()
        assertTrue(notOwned.contains("device_owner"))
        assertTrue(notOwned.contains("denied"))
    }
}
