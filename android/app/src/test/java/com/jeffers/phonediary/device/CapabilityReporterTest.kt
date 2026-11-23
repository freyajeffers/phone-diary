package com.jeffers.phonediary.device

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The exact payload the phone posts. The server refuses an unknown capability name with
 * PT400, which fails the whole report — so one typo would stop every capability being
 * reported, and the parent's page would go back to silence.
 */
class CapabilityReporterTest {
    @Test
    fun `all four capabilities the portal understands are reported`() {
        val names =
            CapabilityReporter
                .describe(true, true, true, true)
                .map { it.jsonObject["capability"]!!.jsonPrimitive.content }
        assertEquals(
            listOf("location", "usage_access", "notification_access", "accessibility"),
            names,
        )
    }

    @Test
    fun `each capability carries a state the server accepts`() {
        val granted =
            CapabilityReporter
                .describe(true, true, true, true)
                .map { it.jsonObject["state"]!!.jsonPrimitive.content }
                .toSet()
        assertEquals(setOf("granted"), granted)

        val denied =
            CapabilityReporter
                .describe(false, false, false, false)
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
            ),
            reported,
        )
    }
}
