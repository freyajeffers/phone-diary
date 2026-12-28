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
    fun `file system consent opens all-files settings directly on api 30+ and prompts below`() {
        val api33 = ConsentPermissionPlan.fileSystemForSdk(33)
        assertEquals("file_system", api33.capability)
        assertEquals(emptyList<String>(), api33.runtimePermissions)
        assertEquals(emptyList<String>(), api33.requiredRuntimePermissions)
        assertEquals("android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION", api33.settingsAction)

        val api29 = ConsentPermissionPlan.fileSystemForSdk(29)
        assertEquals("file_system", api29.capability)
        assertEquals(StoragePermissions.LEGACY_PERMISSIONS, api29.runtimePermissions)
        assertEquals(StoragePermissions.LEGACY_PERMISSIONS, api29.requiredRuntimePermissions)
        assertEquals(null, api29.settingsAction)

        val current = ConsentPermissionPlan.forCategory("file_system")
        assertEquals(ConsentPermissionPlan.fileSystemForSdk(android.os.Build.VERSION.SDK_INT), current)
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
