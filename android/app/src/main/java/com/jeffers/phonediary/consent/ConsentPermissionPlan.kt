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
            // Coarse location exists for place profiles, and it is deliberately its own
            // category: a family that wants "school profile when the phone is at school"
            // must not be made to grant precise tracking for it, and enabling this one
            // never implies the other.
            "location_coarse" to
                ConsentPermission(
                    category = "location_coarse",
                    runtimePermissions = listOf("android.permission.ACCESS_COARSE_LOCATION"),
                    capability = "location",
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
            "call_log" to
                ConsentPermission(
                    category = "call_log",
                    runtimePermissions = listOf("android.permission.READ_CALL_LOG"),
                    capability = "call_log",
                ),
            "sms_metadata" to
                ConsentPermission(
                    category = "sms_metadata",
                    runtimePermissions = listOf("android.permission.READ_SMS"),
                    capability = "sms",
                ),
            "sms_text" to
                ConsentPermission(
                    category = "sms_text",
                    runtimePermissions = listOf("android.permission.READ_SMS"),
                    capability = "sms",
                ),
        )

    fun forCategory(category: String): ConsentPermission =
        permissions[category] ?: throw IllegalArgumentException("unknown consent category: $category")
}
