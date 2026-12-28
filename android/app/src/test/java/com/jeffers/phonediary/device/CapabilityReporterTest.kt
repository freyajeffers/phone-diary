package com.jeffers.phonediary.device

import android.app.Application
import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.admin.UserSpaceAdminOffer
import com.jeffers.phonediary.admin.UserSpaceAdminReporting
import com.jeffers.phonediary.data.AccessibilityState
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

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
        smsState: String = "denied",
        fileSystemState: String = "denied",
    ): Map<String, String> =
        CapabilityReporter
            .describe(
                location,
                usageAccess,
                notificationAccess,
                accessibility,
                callLogState,
                smsState,
                fileSystemState,
            )
            .associate {
                val obj = it.jsonObject
                obj["capability"]!!.jsonPrimitive.content to obj["state"]!!.jsonPrimitive.content
            }

    private fun adminSnapshot(
        isDeviceOwner: Boolean = false,
        adminActive: Boolean = true,
        hasPublishedPolicy: Boolean = true,
        deactivatedAt: String? = null,
    ) = UserSpaceAdminReporting.Snapshot(
        isDeviceOwner = isDeviceOwner,
        adminActive = adminActive,
        hasPublishedPolicy = hasPublishedPolicy,
        deactivatedAt = deactivatedAt,
    )

    private fun deviceAdminEntry(reported: JsonArray): JsonObject =
        reported.single { it.jsonObject["capability"]!!.jsonPrimitive.content == "device_admin" }.jsonObject

    private fun capabilityNames(reported: JsonArray): Set<String> =
        reported.map { it.jsonObject["capability"]!!.jsonPrimitive.content }.toSet()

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
                "sms",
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
        val granted =
            report(grantedLocation, callLogState = "granted", smsState = "granted", fileSystemState = "granted")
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
        assertEquals("denied", denied["sms"])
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
                "sms" to "denied",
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

    @Test
    fun `sms permission reports granted, denied, or unavailable`() {
        assertEquals("granted", CapabilityReporter.smsState(true, true))
        assertEquals("denied", CapabilityReporter.smsState(false, true))
        assertEquals("unavailable", CapabilityReporter.smsState(false, false))
        assertEquals(
            "granted",
            report(grantedLocation, smsState = "granted")["sms"],
        )
    }

    @Test
    fun `the device admin capability carries all four payload fields and an active state`() {
        val reported =
            CapabilityReporter.describe(
                location = grantedLocation,
                usageAccess = true,
                notificationAccess = true,
                accessibility = true,
                deviceAdmin = adminSnapshot(adminActive = true),
            )
        val entry = deviceAdminEntry(reported)
        assertEquals("active", entry["state"]!!.jsonPrimitive.content)

        val payload = entry["payload"]!!.jsonObject
        // The server requires exactly these four keys, so a missing one is a refusal of the
        // whole second call, not an absent value.
        assertEquals(4, payload.size)
        assertEquals(false, payload["isDeviceOwner"]!!.jsonPrimitive.boolean)
        assertEquals(true, payload["adminActive"]!!.jsonPrimitive.boolean)
        assertEquals(true, payload["hasPublishedPolicy"]!!.jsonPrimitive.boolean)
        assertEquals(JsonNull, payload["deactivatedAt"])
    }

    @Test
    fun `a deactivation carries its observed time and an inactive state`() {
        val deactivatedAt = "2026-12-24T05:30:00Z"
        val reported =
            CapabilityReporter.describe(
                location = grantedLocation,
                usageAccess = true,
                notificationAccess = true,
                accessibility = true,
                deviceAdmin = adminSnapshot(adminActive = false, deactivatedAt = deactivatedAt),
            )
        val entry = deviceAdminEntry(reported)
        assertEquals("inactive", entry["state"]!!.jsonPrimitive.content)

        val payload = entry["payload"]!!.jsonObject
        assertEquals(false, payload["adminActive"]!!.jsonPrimitive.boolean)
        assertEquals(deactivatedAt, payload["deactivatedAt"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a device owner is reported as an owner, not as an admin`() {
        val reported =
            CapabilityReporter.describe(
                location = grantedLocation,
                usageAccess = true,
                notificationAccess = true,
                accessibility = true,
                deviceAdmin = adminSnapshot(isDeviceOwner = true, adminActive = false),
            )
        val entry = deviceAdminEntry(reported)
        assertEquals("owner", entry["state"]!!.jsonPrimitive.content)
        val payload = entry["payload"]!!.jsonObject
        assertEquals(true, payload["isDeviceOwner"]!!.jsonPrimitive.boolean)
        assertEquals(false, payload["adminActive"]!!.jsonPrimitive.boolean)
        assertEquals(JsonNull, payload["deactivatedAt"])
    }

    @Test
    fun `a deactivation observed between reports is carried by the next report and stays stable`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var active = true
        val facts = { _: Context -> UserSpaceAdminOffer.Facts(false, active, true) }

        fun secondCall(): JsonObject {
            val calls = mutableListOf<JsonArray>()
            CapabilityReporter.report(
                send = { capabilities ->
                    calls += capabilities
                    JsonObject(emptyMap())
                },
                context = context,
                facts = facts,
            )
            assertEquals(2, calls.size)
            return deviceAdminEntry(calls[1])
        }

        val activeEntry = secondCall()
        assertEquals("active", activeEntry["state"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, activeEntry["payload"]!!.jsonObject["deactivatedAt"])

        active = false
        val deactivatedEntry = secondCall()
        assertEquals("inactive", deactivatedEntry["state"]!!.jsonPrimitive.content)
        val deactivatedAt = deactivatedEntry["payload"]!!.jsonObject["deactivatedAt"]!!.jsonPrimitive.content
        assertNotNull(deactivatedAt)

        // Still off: the same time is carried, not a fresh one and not a null — the parent
        // should see the deactivation once, not a moving target every sync.
        val stillOff = secondCall()
        assertEquals("inactive", stillOff["state"]!!.jsonPrimitive.content)
        assertEquals(deactivatedAt, stillOff["payload"]!!.jsonObject["deactivatedAt"]!!.jsonPrimitive.content)
    }

    @Test
    fun `an older server refusing the second call does not lose the base report`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val calls = mutableListOf<JsonArray>()

        CapabilityReporter.report(
            send = { capabilities ->
                calls += capabilities
                if (calls.size == 2) throw IOException("old server: unknown capability device_admin")
                JsonObject(emptyMap())
            },
            context = context,
            facts = { _: Context -> UserSpaceAdminOffer.Facts(false, false, true) },
        )

        assertEquals(2, calls.size)
        val base = capabilityNames(calls[0])
        val optional = capabilityNames(calls[1])
        assertTrue(
            "the base report must carry the grants it always had",
            base.containsAll(listOf("location", "location_precise", "sms", "file_system")),
        )
        assertFalse("the new name must not be in the base call", base.contains("device_admin"))
        assertFalse("location_background is deliberately an optional name, so it is not in the base", base.contains("location_background"))
        assertTrue("the new name must ride the second call", optional.contains("device_admin"))
        assertTrue(
            "the second call must still carry the optional names it always carried",
            optional.containsAll(listOf("location_background", "envelope_v2")),
        )
    }

    @Test
    fun `the sync report carries the device admin state in the second call`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val calls = mutableListOf<JsonArray>()

        CapabilityReporter.report(
            send = { capabilities ->
                calls += capabilities
                JsonObject(emptyMap())
            },
            context = context,
            facts = { _: Context -> UserSpaceAdminOffer.Facts(false, true, true) },
        )

        assertEquals(2, calls.size)
        val optional = calls[1]
        val optionalEntry = optional.last().jsonObject
        assertEquals("device_admin", optionalEntry["capability"]!!.jsonPrimitive.content)
        assertTrue(capabilityNames(optional).contains("device_admin"))
    }

    @Test
    fun `a failure to read the admin state omits only that capability`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val calls = mutableListOf<JsonArray>()

        CapabilityReporter.report(
            send = { capabilities ->
                calls += capabilities
                JsonObject(emptyMap())
            },
            context = context,
            facts = { _: Context -> throw IllegalStateException("no device policy manager") },
        )

        assertEquals(2, calls.size)
        assertFalse(capabilityNames(calls[1]).contains("device_admin"))
        assertTrue(capabilityNames(calls[0]).contains("location"))
    }
}
