package com.jeffers.phonediary.consent

/** The Android grant that must accompany one server consent category. */
data class ConsentPermission(
    val category: String,
    val runtimePermissions: List<String> = emptyList(),
    val requiredRuntimePermissions: List<String> = runtimePermissions,
    val settingsAction: String? = null,
    val capability: String,
)

/** Explicit vocabulary shared by onboarding, permission checks, and consent recording. */
object ConsentPermissionPlan {
    private val permissions =
        mapOf(
            "location" to
                ConsentPermission(
                    category = "location",
                    runtimePermissions =
                        listOf(
                            "android.permission.ACCESS_COARSE_LOCATION",
                            "android.permission.ACCESS_FINE_LOCATION",
                        ),
                    requiredRuntimePermissions = listOf("android.permission.ACCESS_COARSE_LOCATION"),
                    capability = "location",
                ),
            "location_precise" to
                ConsentPermission(
                    category = "location_precise",
                    runtimePermissions = listOf("android.permission.ACCESS_FINE_LOCATION"),
                    capability = "location_precise",
                ),
            "usage" to
                ConsentPermission(
                    category = "usage",
                    settingsAction = "android.settings.USAGE_ACCESS_SETTINGS",
                    capability = "usage_access",
                ),
            "screen" to
                ConsentPermission(
                    category = "screen",
                    settingsAction = "android.settings.ACCESSIBILITY_SETTINGS",
                    capability = "accessibility",
                ),
            "screen_text" to
                ConsentPermission(
                    category = "screen_text",
                    settingsAction = "android.settings.ACCESSIBILITY_SETTINGS",
                    capability = "accessibility",
                ),
            "notifications" to
                ConsentPermission(
                    category = "notifications",
                    settingsAction = "android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS",
                    capability = "notification_access",
                ),
            "notification_text" to
                ConsentPermission(
                    category = "notification_text",
                    settingsAction = "android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS",
                    capability = "notification_access",
                ),
        )

    fun forCategory(category: String): ConsentPermission =
        permissions[category] ?: throw IllegalArgumentException("unknown consent category: $category")
}
