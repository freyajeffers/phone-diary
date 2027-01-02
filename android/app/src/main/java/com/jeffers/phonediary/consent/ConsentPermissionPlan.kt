package com.jeffers.phonediary.consent

import com.jeffers.phonediary.StoragePermissions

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
            ConsentPreferences.CATEGORY_CALL_LOG to
                ConsentPermission(
                    category = ConsentPreferences.CATEGORY_CALL_LOG,
                    runtimePermissions = listOf("android.permission.READ_CALL_LOG"),
                    capability = "call_log",
                ),
            ConsentPreferences.CATEGORY_SMS_METADATA to
                ConsentPermission(
                    category = ConsentPreferences.CATEGORY_SMS_METADATA,
                    runtimePermissions = listOf("android.permission.READ_SMS"),
                    capability = "sms",
                ),
            ConsentPreferences.CATEGORY_SMS_TEXT to
                ConsentPermission(
                    category = ConsentPreferences.CATEGORY_SMS_TEXT,
                    runtimePermissions = listOf("android.permission.READ_SMS"),
                    capability = "sms",
                ),
            // The media grants. `runtimePermissions` is what the prompt asks for and
            // `requiredRuntimePermissions` is what must be held before consent can be
            // recorded; both come from StoragePermissions, which is the one place the
            // API 33 split (three granular media grants) and the legacy single grant
            // are distinguished. This entry is the API 33+ set; `forCategory` rebuilds it
            // for the running SDK so an older image gets the set its Android knows.
            "file_system" to
                ConsentPermission(
                    category = "file_system",
                    runtimePermissions = StoragePermissions.MEDIA_PERMISSIONS,
                    requiredRuntimePermissions = StoragePermissions.MEDIA_PERMISSIONS,
                    capability = "file_system",
                ),
        )

    fun forCategory(category: String): ConsentPermission {
        val permission =
            permissions[category] ?: throw IllegalArgumentException("unknown consent category: $category")
        // The storage grant is the one SDK-dependent set: resolved here, per call,
        // rather than frozen into the map when the object was first touched.
        return if (category == "file_system") {
            permission.copyForStorageSdk(android.os.Build.VERSION.SDK_INT)
        } else {
            permission
        }
    }

    internal fun fileSystemForSdk(sdkInt: Int): ConsentPermission {
        val base = permissions.getValue("file_system")
        return base.copyForStorageSdk(sdkInt)
    }

    private fun ConsentPermission.copyForStorageSdk(sdkInt: Int): ConsentPermission {
        // All-files access is special access with no runtime prompt: on API 30+ the only
        // way to hold it is the switch on this app's Settings page, and
        // StoragePermissions.isGranted checks Environment.isExternalStorageManager() alone.
        // Leaving media runtime permissions empty on API 30+ lets ConsentAccessSection open
        // the all-files Settings page directly without a redundant media permission dialog.
        // Below API 30 there is no all-files grant, so the legacy read grant is the whole ask.
        return if (StoragePermissions.allFilesSupported(sdkInt)) {
            copy(
                runtimePermissions = emptyList(),
                requiredRuntimePermissions = emptyList(),
                settingsAction = "android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION",
            )
        } else {
            val forSdk = StoragePermissions.forSdk(sdkInt)
            copy(
                runtimePermissions = forSdk,
                requiredRuntimePermissions = forSdk,
                settingsAction = null,
            )
        }
    }
}
