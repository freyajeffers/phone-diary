package com.jeffers.phonediary.consent

import org.junit.Assert.assertEquals
import org.junit.Test

class ConsentPermissionPlanTest {
    @Test
    fun `each consent category maps to its corresponding Android grant`() {
        assertEquals(
            listOf("android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_FINE_LOCATION"),
            ConsentPermissionPlan.forCategory("location").runtimePermissions,
        )
        assertEquals(
            listOf("android.permission.ACCESS_FINE_LOCATION"),
            ConsentPermissionPlan.forCategory("location_precise").runtimePermissions,
        )
        assertEquals("usage_access", ConsentPermissionPlan.forCategory("usage").capability)
        assertEquals("accessibility", ConsentPermissionPlan.forCategory("screen").capability)
        assertEquals("accessibility", ConsentPermissionPlan.forCategory("screen_text").capability)
        assertEquals("notification_access", ConsentPermissionPlan.forCategory("notifications").capability)
        assertEquals("notification_access", ConsentPermissionPlan.forCategory("notification_text").capability)
        assertEquals(
            listOf("android.permission.READ_CALL_LOG"),
            ConsentPermissionPlan.forCategory("call_log").requiredRuntimePermissions,
        )
        assertEquals("call_log", ConsentPermissionPlan.forCategory("call_log").capability)
        assertEquals(
            listOf("android.permission.READ_SMS"),
            ConsentPermissionPlan.forCategory("sms_metadata").requiredRuntimePermissions,
        )
        assertEquals("sms", ConsentPermissionPlan.forCategory("sms_metadata").capability)
        assertEquals("sms", ConsentPermissionPlan.forCategory("sms_text").capability)
    }

    @Test
    fun `plan exposes Android permission names and explicit settings actions`() {
        assertEquals(
            listOf("android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_FINE_LOCATION"),
            ConsentPermissionPlan.forCategory("location").runtimePermissions,
        )
        assertEquals("android.settings.USAGE_ACCESS_SETTINGS", ConsentPermissionPlan.forCategory("usage").settingsAction)
        assertEquals("android.settings.ACCESSIBILITY_SETTINGS", ConsentPermissionPlan.forCategory("screen").settingsAction)
        assertEquals(
            "android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS",
            ConsentPermissionPlan.forCategory("notifications").settingsAction,
        )
    }

    @Test
    fun `unknown consent category is rejected rather than treated as granted`() {
        val exception = runCatching { ConsentPermissionPlan.forCategory("unknown") }.exceptionOrNull()
        assertEquals(IllegalArgumentException::class.java, exception?.javaClass)
    }
}
