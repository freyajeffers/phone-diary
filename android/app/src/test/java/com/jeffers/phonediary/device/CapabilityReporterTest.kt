package com.jeffers.phonediary.device

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The exact payload the phone posts. The server refuses an unknown capability name with
 * PT400, which fails the whole report — so one typo would stop every capability being
 * reported, and the parent's page would go back to silence.
 */
class CapabilityReporterTest {
    @Test
    fun `notification listener parser accepts a granted service with nested class name`() {
        val enabled =
            listOf(
                "com.google.android.projection.gearhead/com.google.android.gearhead.notifications." +
                    "SharedNotificationListenerManager\$ListenerService",
                "com.jeffers.phonediary/com.jeffers.phonediary.notifications.NotificationCollector",
            ).joinToString(":")

        val app = "com.jeffers.phonediary"
        assertTrue(CapabilityReporter.hasNotificationListener(app, enabled))
    }

    @Test
    fun `notification listener parser rejects absent or unrelated services`() {
        assertFalse(CapabilityReporter.hasNotificationListener("com.jeffers.phonediary", null))
        assertFalse(
            CapabilityReporter.hasNotificationListener(
                "com.jeffers.phonediary",
                "com.example.other/com.example.OtherListener",
            ),
        )
    }

    @Test
    fun `all capabilities the portal understands are reported`() {
        val names =
            CapabilityReporter
                .describe(true, true, true, true, true)
                .map { it.jsonObject["capability"]!!.jsonPrimitive.content }
        assertEquals(
            listOf("location", "location_precise", "usage_access", "notification_access", "accessibility"),
            names,
        )
    }

    @Test
    fun `each capability carries a state the server accepts`() {
        val granted =
            CapabilityReporter
                .describe(true, true, true, true, true)
                .map { it.jsonObject["state"]!!.jsonPrimitive.content }
                .toSet()
        assertEquals(setOf("granted"), granted)

        val denied =
            CapabilityReporter
                .describe(false, false, false, false, false)
                .map { it.jsonObject["state"]!!.jsonPrimitive.content }
                .toSet()
        assertEquals(setOf("denied"), denied)
    }

    @Test
    fun `a mixed phone reports each capability on its own`() {
        val reported =
            CapabilityReporter
                .describe(true, false, false, true, true)
                .associate {
                    val obj = it.jsonObject
                    obj["capability"]!!.jsonPrimitive.content to obj["state"]!!.jsonPrimitive.content
                }
        assertEquals(
            mapOf(
                "location" to "granted",
                "location_precise" to "denied",
                "usage_access" to "denied",
                "notification_access" to "granted",
                "accessibility" to "granted",
            ),
            reported,
        )
    }
}
