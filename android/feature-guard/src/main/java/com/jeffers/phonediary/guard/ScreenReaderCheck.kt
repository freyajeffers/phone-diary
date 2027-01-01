package com.jeffers.phonediary.guard

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.view.accessibility.AccessibilityManager

/**
 * Whether a screen reader is active on this device.
 *
 * Checks both touch exploration (TalkBack's primary gesture mode) and enabled spoken-feedback
 * accessibility services (for users navigating with a keyboard or switch while TalkBack speech
 * is enabled). Confirmation flows use this to hold the screen open with a manual Continue button
 * instead of auto-dismissing after 1.2 seconds (WCAG 2.2 SC 2.2.1).
 */
fun isScreenReaderActive(context: Context): Boolean {
    val manager = context.getSystemService(AccessibilityManager::class.java) ?: return false
    if (manager.isTouchExplorationEnabled) return true
    if (!manager.isEnabled) return false
    val spoken =
        manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_SPOKEN)
    return spoken.isNotEmpty()
}
