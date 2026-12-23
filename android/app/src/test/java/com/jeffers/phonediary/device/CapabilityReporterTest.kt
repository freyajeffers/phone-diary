package com.jeffers.phonediary.device

import android.app.Application
import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.data.AccessibilityState
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The exact payload the phone posts. The server refuses an unknown capability name or
 * state with PT400, which fails the whole report — so one typo would stop every
 * capability being reported, and the parent's page would go back to silence.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CapabilityReporterTest {
    private val grantedLocation =
        LocationAccess(
            permitted = true,
            precise = true,
            masterSwitchOn = true,
            backgroundGranted = true,
        )

    private fun report(
        location: LocationAccess,
        usageAccess: Boolean = true,
        notificationAccess: Boolean = true,
        accessibility: Boolean = true,
        callLogState: String = "denied",
        fileSystemState: String = "denied",
    ): Map<String, String> =
        CapabilityReporter
            .describe(location, usageAccess, notificationAccess, accessibility, callLogState, fileSystemState)
            .associate {
                val obj = it.jsonObject
                obj["capability"]!!.jsonPrimitive.content to obj["state"]!!.jsonPrimitive.content
            }

    @Test
    fun `accessibility capability follows AccessibilityState when the master switch flips`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val resolver = context.contentResolver
        Settings.Secure.putString(
            resolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            AccessibilityState.COMPONENT,
        )

        Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        assertFalse(CapabilityReporter.hasAccessibility(context))

        Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        assertTrue(CapabilityReporter.hasAccessibility(context))
    }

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
        assertFalse(CapabilityReporter.hasNotificationListener("com.jeffers.phonediary", ""))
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
            report(grantedLocation).keys.toList()
        assertEquals(
            listOf(
                "location",
                "location_precise",
                "location_background",
                "usage_access",
                "notification_access",
                "accessibility",
                "call_log",
                "file_system",
                // R10-05: this build can verify a tagged envelope, which is what makes a v2
                // policy safe to hand it. It travels with the optional set, because a server
                // that predates the name refuses the whole call it arrives in.
                "envelope_v2",
            ),
            names,
        )
    }

    @Test
    fun `each capability carries a state the server accepts`() {
        val granted = report(grantedLocation, callLogState = "granted", fileSystemState = "granted")
        // `envelope_v2` is always granted — it is a statement about this build, not a
        // permission — so it is removed before the all-denied phone is compared.
        assertEquals(setOf("granted"), (granted - "envelope_v2").values.toSet())

        val denied =
            report(
                LocationAccess(
                    permitted = false,
                    precise = false,
                    masterSwitchOn = true,
                    backgroundGranted = false,
                ),
                usageAccess = false,
                notificationAccess = false,
                accessibility = false,
            )
        assertEquals(setOf("denied"), (denied - "envelope_v2").values.toSet())
        assertEquals("granted", denied["envelope_v2"])
        assertEquals("denied", denied["call_log"])
    }

    @Test
    fun `a granted permission with the phone's location switch off is unavailable, not denied`() {
        val reported =
            report(
                LocationAccess(
                    permitted = true,
                    precise = true,
                    masterSwitchOn = false,
                    backgroundGranted = false,
                ),
            )

        // The distinction the portal needed: the permission is fine, so sending a parent to
        // the app's permission page is the wrong fix. `unavailable` is the phone's switch.
        assertEquals("unavailable", reported["location"])
        assertEquals("unavailable", reported["location_precise"])
    }

    @Test
    fun `a foreground-only grant is reported as its own capability instead of being hidden`() {
        val reported =
            report(
                LocationAccess(
                    permitted = true,
                    precise = true,
                    masterSwitchOn = true,
                    backgroundGranted = false,
                ),
            )

        // `location` stays granted on purpose: collection works while the app is open, and
        // the consent gate reads `granted` as "this category may be enabled". Blocking that
        // here would leave a family unable to turn location collection on at all, over a
        // setting they can change in the phone's permission page.
        assertEquals("granted", reported["location"])
        assertEquals("denied", reported["location_background"])
    }

    @Test
    fun `a mixed phone reports each capability on its own`() {
        assertEquals(
            mapOf(
                "location" to "granted",
                "location_precise" to "denied",
                "location_background" to "denied",
                "usage_access" to "denied",
                "notification_access" to "granted",
                "accessibility" to "granted",
                "call_log" to "denied",
                "file_system" to "denied",
                "envelope_v2" to "granted",
            ),
            report(
                LocationAccess(
                    permitted = true,
                    precise = false,
                    masterSwitchOn = true,
                    backgroundGranted = false,
                ),
                usageAccess = false,
                notificationAccess = true,
                accessibility = true,
            ),
        )
    }

    @Test
    fun `file system access is reported as its own capability, granted only when the grant is held`() {
        // The server refuses a file_system consent row until this name has been reported
        // granted within the last 24 hours, so a missing grant must be said, not omitted.
        assertEquals("denied", report(grantedLocation)["file_system"])
        assertEquals("granted", report(grantedLocation, fileSystemState = "granted")["file_system"])
    }

    @Test
    fun `call log permission reports granted, denied, or unavailable`() {
        assertEquals("granted", CapabilityReporter.callLogState(true, true))
        assertEquals("denied", CapabilityReporter.callLogState(false, true))
        assertEquals("unavailable", CapabilityReporter.callLogState(false, false))
        assertEquals(
            "granted",
            report(grantedLocation, callLogState = "granted")["call_log"],
        )
    }
}
