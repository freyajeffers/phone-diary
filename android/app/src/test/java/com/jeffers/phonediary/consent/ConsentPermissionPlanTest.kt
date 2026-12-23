package com.jeffers.phonediary.consent

import com.jeffers.phonediary.StoragePermissions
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
    fun `file system consent maps to the storage permission set for this sdk`() {
        val plan = ConsentPermissionPlan.forCategory("file_system")
        assertEquals("file_system", plan.capability)
        assertEquals(StoragePermissions.current(), plan.runtimePermissions)
        assertEquals(StoragePermissions.current(), plan.requiredRuntimePermissions)
        // The set is decided per call, not frozen when the object was first touched:
        // on this host (API 33+) that is the three granular media grants.
        assertEquals(StoragePermissions.forSdk(android.os.Build.VERSION.SDK_INT), plan.runtimePermissions)
        // All-files access has no runtime prompt: where the platform has it, the plan names
        // the Settings page that holds the switch, so the consent screen has one action.
        assertEquals(
            if (StoragePermissions.allFilesSupported()) {
                "android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION"
            } else {
                null
            },
            plan.settingsAction,
        )
    }

    @Test
    fun `the media set is the granular one on 33 and the legacy one below`() {
        assertEquals(StoragePermissions.MEDIA_PERMISSIONS, StoragePermissions.forSdk(33))
        assertEquals(StoragePermissions.LEGACY_PERMISSIONS, StoragePermissions.forSdk(32))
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
