package com.jeffers.phonediary.limits

import android.database.ContentObserver
import android.net.Uri
import android.os.Handler

/**
 * Reconciles the local guard when the user changes Accessibility settings.
 * Registration belongs to the long-lived AccessibilityService; this observer
 * has no retained Activity or Context reference and is safe to unregister.
 */
class AccessibilitySettingsObserver(
    handler: Handler,
    private val onChanged: () -> Unit,
) : ContentObserver(handler) {
    override fun onChange(
        selfChange: Boolean,
        uri: Uri?,
    ) {
        if (isRelevant(uri)) onChanged()
    }

    companion object {
        private const val ACCESSIBILITY_SETTING = "enabled_accessibility_services"

        fun isRelevant(uri: Uri?): Boolean =
            isRelevantPath(
                uri?.path,
            )

        fun isRelevantPath(path: String?): Boolean = path == null || path.endsWith("/$ACCESSIBILITY_SETTING")
    }
}
