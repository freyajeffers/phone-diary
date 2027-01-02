package com.jeffers.phonediary.screens

import android.content.Context
import com.jeffers.phonediary.admin.UserSpaceAdminOffer
import com.jeffers.phonediary.data.PolicyStore
import com.jeffers.phonediary.device.CapabilityReporter
import com.jeffers.phonediary.readHomePermissionState
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * The ordered Android setup steps walked after pairing completes.
 *
 * The order matches the parent's path from basic notices to enforcement, usage/notification
 * visibility, uninstall deterrence, and background reliability.
 */
enum class SetupWizardStep {
    NOTIFICATIONS,
    ACCESSIBILITY,
    USAGE_ACCESS,
    NOTIFICATION_LISTENER,
    DEVICE_ADMIN,
    BATTERY_OPTIMIZATION,
}

/**
 * Live Android grant and device-management state used by both the post-pairing wizard and
 * the auto-hiding Home/Settings setup checklist.
 */
internal data class SetupWizardSnapshot(
    val notificationsGranted: Boolean,
    val accessibilityGranted: Boolean,
    val usageAccessGranted: Boolean,
    val notificationListenerGranted: Boolean,
    val deviceAdminActive: Boolean,
    val isDeviceOwner: Boolean,
    val batteryUnrestricted: Boolean,
    val restrictedSettingsMayApply: Boolean = false,
    val requiredCategories: Set<String> = emptySet(),
)

/**
 * Pure step progression and checklist visibility rules.
 *
 * Every decision is derived from live Android system state rather than button presses or
 * remembered UI clicks.
 */
internal object SetupWizardPlan {
    fun applicableSteps(snapshot: SetupWizardSnapshot): List<SetupWizardStep> =
        SetupWizardStep.entries.filterNot { step ->
            step == SetupWizardStep.DEVICE_ADMIN && snapshot.isDeviceOwner
        }

    fun isStepComplete(
        step: SetupWizardStep,
        snapshot: SetupWizardSnapshot,
    ): Boolean =
        when (step) {
            SetupWizardStep.NOTIFICATIONS -> snapshot.notificationsGranted
            SetupWizardStep.ACCESSIBILITY -> snapshot.accessibilityGranted
            SetupWizardStep.USAGE_ACCESS -> snapshot.usageAccessGranted
            SetupWizardStep.NOTIFICATION_LISTENER -> snapshot.notificationListenerGranted
            SetupWizardStep.DEVICE_ADMIN -> snapshot.isDeviceOwner || snapshot.deviceAdminActive
            SetupWizardStep.BATTERY_OPTIMIZATION -> snapshot.batteryUnrestricted
        }

    fun remainingSteps(snapshot: SetupWizardSnapshot): List<SetupWizardStep> =
        applicableSteps(snapshot).filterNot { step -> isStepComplete(step, snapshot) }

    fun allComplete(snapshot: SetupWizardSnapshot): Boolean = remainingSteps(snapshot).isEmpty()

    fun shouldShowChecklist(snapshot: SetupWizardSnapshot): Boolean = !allComplete(snapshot)

    /**
     * Android 13+ hides Accessibility and Notification Listener switches for sideloaded installs,
     * so the guide appears before opening either setting while the grant is still missing.
     */
    fun shouldShowRestrictedSettingsGuide(
        step: SetupWizardStep,
        snapshot: SetupWizardSnapshot,
    ): Boolean =
        snapshot.restrictedSettingsMayApply &&
            !isStepComplete(step, snapshot) &&
            (step == SetupWizardStep.ACCESSIBILITY || step == SetupWizardStep.NOTIFICATION_LISTENER)

    /**
     * Keeps the user on [current] while it is still applicable and ungranted; otherwise advances
     * linearly to the next ungranted step (wrapping to the first remaining step if needed), or
     * returns null once every applicable step is granted.
     */
    fun resolveActiveStep(
        current: SetupWizardStep?,
        snapshot: SetupWizardSnapshot,
    ): SetupWizardStep? {
        val applicable = applicableSteps(snapshot)
        val remaining = applicable.filterNot { isStepComplete(it, snapshot) }
        if (remaining.isEmpty()) return null
        if (current != null && current in remaining) return current
        val currentIndex = current?.let { applicable.indexOf(it) } ?: -1
        val nextAfterCurrent =
            if (currentIndex >= 0) {
                applicable
                    .drop(currentIndex + 1)
                    .firstOrNull { !isStepComplete(it, snapshot) }
            } else {
                null
            }
        return nextAfterCurrent ?: remaining.first()
    }

    /** Advances past [current] to the next ungranted step, wrapping around if earlier steps remain. */
    fun nextStepAfterSkip(
        current: SetupWizardStep,
        snapshot: SetupWizardSnapshot,
    ): SetupWizardStep? {
        val applicable = applicableSteps(snapshot)
        val currentIndex = applicable.indexOf(current)
        if (currentIndex < 0) return remainingSteps(snapshot).firstOrNull()
        val after =
            applicable
                .drop(currentIndex + 1)
                .firstOrNull { !isStepComplete(it, snapshot) }
        if (after != null) return after
        return applicable
            .take(currentIndex)
            .firstOrNull { !isStepComplete(it, snapshot) }
    }
}

private const val CAPABILITY_GRANTED = "granted"

internal fun readSetupWizardSnapshot(context: Context): SetupWizardSnapshot {
    val home = readHomePermissionState(context)
    val capabilities =
        runCatching { parseCapabilityStates(CapabilityReporter.snapshot(context)) }
            .getOrDefault(emptyMap())
    val admin =
        runCatching { UserSpaceAdminOffer.read(context) }
            .getOrDefault(
                UserSpaceAdminOffer.Facts(
                    isDeviceOwner = false,
                    adminActive = false,
                    hasPublishedPolicy = false,
                ),
            )
    val requiredCategories =
        runCatching { PolicyStore(context).requiredCategories() }
            .getOrDefault(emptySet())
    return SetupWizardSnapshot(
        notificationsGranted = home.notificationsGranted,
        accessibilityGranted = home.accessibilityGranted,
        usageAccessGranted = capabilities["usage_access"] == CAPABILITY_GRANTED,
        notificationListenerGranted = capabilities["notification_access"] == CAPABILITY_GRANTED,
        deviceAdminActive = admin.adminActive,
        isDeviceOwner = admin.isDeviceOwner,
        batteryUnrestricted = home.batteryUnrestricted,
        restrictedSettingsMayApply = home.restrictedSettingsMayApply,
        requiredCategories = requiredCategories,
    )
}

internal fun parseCapabilityStates(snapshot: JsonArray): Map<String, String> =
    snapshot
        .mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val capability = item["capability"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val state = item["state"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            capability to state
        }.toMap()

/**
 * Local persistence for post-pairing wizard progress and completion.
 *
 * Stored per enrolled device so screen rotation, Android Settings round-trips, and process
 * restarts resume the active step without forcing already-paired phones into the wizard.
 */
internal class SetupWizardStore(
    context: Context,
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun startForNewPairing(deviceId: String) {
        prefs
            .edit()
            .putString(KEY_DEVICE_ID, deviceId)
            .putBoolean(KEY_IN_PROGRESS, true)
            .putBoolean(KEY_COMPLETED, false)
            .putString(KEY_ACTIVE_STEP, SetupWizardStep.NOTIFICATIONS.name)
            .apply()
    }

    fun shouldShowWizard(deviceId: String): Boolean =
        prefs.getString(KEY_DEVICE_ID, null) == deviceId &&
            prefs.getBoolean(KEY_IN_PROGRESS, false) &&
            !prefs.getBoolean(KEY_COMPLETED, false)

    fun activeStep(deviceId: String): SetupWizardStep? {
        if (prefs.getString(KEY_DEVICE_ID, null) != deviceId) return null
        val stored = prefs.getString(KEY_ACTIVE_STEP, null) ?: return null
        return runCatching { SetupWizardStep.valueOf(stored) }.getOrNull()
    }

    fun setActiveStep(
        deviceId: String,
        step: SetupWizardStep,
    ) {
        prefs
            .edit()
            .putString(KEY_DEVICE_ID, deviceId)
            .putString(KEY_ACTIVE_STEP, step.name)
            .apply()
    }

    fun markDeferred(deviceId: String) {
        prefs
            .edit()
            .putString(KEY_DEVICE_ID, deviceId)
            .putBoolean(KEY_IN_PROGRESS, false)
            .apply()
    }

    fun resume(
        deviceId: String,
        step: SetupWizardStep? = null,
    ) {
        val editor =
            prefs
                .edit()
                .putString(KEY_DEVICE_ID, deviceId)
                .putBoolean(KEY_IN_PROGRESS, true)
                .putBoolean(KEY_COMPLETED, false)
        if (step != null) {
            editor.putString(KEY_ACTIVE_STEP, step.name)
        }
        editor.apply()
    }

    fun markCompleted(deviceId: String) {
        prefs
            .edit()
            .putString(KEY_DEVICE_ID, deviceId)
            .putBoolean(KEY_IN_PROGRESS, false)
            .putBoolean(KEY_COMPLETED, true)
            .remove(KEY_ACTIVE_STEP)
            .apply()
    }

    fun isCompleted(deviceId: String): Boolean =
        prefs.getString(KEY_DEVICE_ID, null) == deviceId &&
            prefs.getBoolean(KEY_COMPLETED, false)

    fun clear() {
        prefs.edit().clear().apply()
    }

    companion object {
        private const val PREFS_NAME = "post_pairing_setup"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_IN_PROGRESS = "in_progress"
        private const val KEY_COMPLETED = "completed"
        private const val KEY_ACTIVE_STEP = "active_step"
    }
}
