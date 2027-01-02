package com.jeffers.phonediary

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.jeffers.phonediary.admin.UserSpaceAdminOffer
import com.jeffers.phonediary.consent.ConsentPreferences
import com.jeffers.phonediary.data.AccessibilityState
import com.jeffers.phonediary.device.BatteryOptimization
import com.jeffers.phonediary.device.BatteryStanding
import com.jeffers.phonediary.device.CapabilityReporter
import com.jeffers.phonediary.device.InstallSource
import com.jeffers.phonediary.screens.BatteryGuidance
import com.jeffers.phonediary.screens.RestrictedSettingsGuideCard
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PdCalloutBox
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PdPrimaryButton
import com.jeffers.phonediary.ui.PdStatusBanner
import kotlinx.coroutines.delay

internal enum class HomePermissionCard {
    ACCESSIBILITY,
    NOTIFICATIONS,
    CALL_LOG,
    FILE_SYSTEM,
}

internal enum class SetupChecklistItem {
    NOTIFICATIONS,
    ACCESSIBILITY,
    USAGE_ACCESS,
    NOTIFICATION_LISTENER,
    DEVICE_ADMIN,
    CALL_LOG,
    FILE_SYSTEM,
    BATTERY_OPTIMIZATION,
}

internal data class SetupChecklistEntry(
    val item: SetupChecklistItem,
    val completed: Boolean,
)

/**
 * The phone's setup-checklist state, read from live Android system APIs as one value.
 *
 * Defaults on optional or newer fields stay quiet so callers/tests that only set the core
 * accessibility and notification grants do not accidentally raise unrelated prompts.
 *
 * [fileSystemConsentOn] and [fileSystemGranted] are the filesystem-metadata pair, and they
 * are deliberately two facts rather than one: Android's grant without the child's opt-in
 * records nothing, and the opt-in without the grant can only ask. Call-log access follows
 * the same separation, with [callLogAvailable] preventing an impossible prompt on a device
 * without telephony hardware.
 */
internal data class HomePermissionState(
    val accessibilityGranted: Boolean,
    val notificationsGranted: Boolean,
    val batteryUnrestricted: Boolean = true,
    val restrictedSettingsMayApply: Boolean = false,
    val callLogConsentOn: Boolean = false,
    val callLogGranted: Boolean = false,
    val callLogAvailable: Boolean = true,
    val fileSystemConsentOn: Boolean = false,
    val fileSystemGranted: Boolean = false,
    val usageAccessGranted: Boolean = true,
    val notificationListenerGranted: Boolean = true,
    val deviceAdminEligible: Boolean = false,
    val deviceAdminActive: Boolean = false,
)

internal fun visiblePermissionCards(state: HomePermissionState): List<HomePermissionCard> =
    buildList {
        if (!state.accessibilityGranted) add(HomePermissionCard.ACCESSIBILITY)
        if (!state.notificationsGranted) add(HomePermissionCard.NOTIFICATIONS)
        // Only after the child turns the category on: a card asking for call history access
        // before she has agreed to call-log collection would be a prompt for something the
        // phone is not collecting. Devices without telephony have no request they can fulfill.
        if (state.callLogConsentOn && state.callLogAvailable && !state.callLogGranted) {
            add(HomePermissionCard.CALL_LOG)
        }
        // Only after the child turns the category on: a card asking for media access
        // before she has agreed to file metadata collection would be a prompt for
        // something the phone is not collecting.
        if (state.fileSystemConsentOn && !state.fileSystemGranted) add(HomePermissionCard.FILE_SYSTEM)
    }

internal fun setupChecklistEntries(state: HomePermissionState): List<SetupChecklistEntry> =
    buildList {
        add(SetupChecklistEntry(SetupChecklistItem.NOTIFICATIONS, state.notificationsGranted))
        add(SetupChecklistEntry(SetupChecklistItem.ACCESSIBILITY, state.accessibilityGranted))
        add(SetupChecklistEntry(SetupChecklistItem.USAGE_ACCESS, state.usageAccessGranted))
        add(SetupChecklistEntry(SetupChecklistItem.NOTIFICATION_LISTENER, state.notificationListenerGranted))
        if (state.deviceAdminEligible) {
            add(SetupChecklistEntry(SetupChecklistItem.DEVICE_ADMIN, state.deviceAdminActive))
        }
        if (state.callLogConsentOn && state.callLogAvailable) {
            add(SetupChecklistEntry(SetupChecklistItem.CALL_LOG, state.callLogGranted))
        }
        if (state.fileSystemConsentOn) {
            add(SetupChecklistEntry(SetupChecklistItem.FILE_SYSTEM, state.fileSystemGranted))
        }
        add(SetupChecklistEntry(SetupChecklistItem.BATTERY_OPTIMIZATION, state.batteryUnrestricted))
    }

internal fun shouldShowSetupChecklist(state: HomePermissionState): Boolean {
    val entries = setupChecklistEntries(state)
    return entries.any { !it.completed }
}

/** Battery guidance is shown until the exemption is proven, never on a failed read. */
internal fun shouldShowBatteryGuidance(state: HomePermissionState): Boolean = !state.batteryUnrestricted

/**
 * The restricted-settings guide is for a greyed-out switch, so it needs a missing grant as
 * well as an installer Android would restrict. Android gates Accessibility and Notification
 * access with the same restricted-settings allowance.
 */
internal fun shouldShowRestrictedSettingsGuide(state: HomePermissionState): Boolean =
    state.restrictedSettingsMayApply &&
        (!state.accessibilityGranted || !state.notificationsGranted || !state.notificationListenerGranted)

private const val PERMISSION_STATE_POLL_MS = 2_000L

/**
 * Unified auto-hiding Setup Checklist card rendered directly below the top status banner on
 * `PairedHomeTab`. Re-reads all permission, admin, and battery states from live Android APIs
 * on `ON_RESUME` and periodic polling, and hides completely once every required item is granted.
 */
@Composable
internal fun GuardSection(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var state by remember { mutableStateOf(readHomePermissionState(context)) }
    var settingsNotice by remember { mutableStateOf<String?>(null) }
    var callLogRequestFailed by remember { mutableStateOf(false) }

    val refresh: () -> Unit = {
        state = readHomePermissionState(context)
    }

    val notificationPermissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            refresh()
        }
    val callLogPermissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            callLogRequestFailed = false
            refresh()
        }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                refresh()
                delay(PERMISSION_STATE_POLL_MS)
            }
        }
    }

    if (!shouldShowSetupChecklist(state)) return

    val cards = setupChecklistEntries(state)
    val completedCount = cards.count { it.completed }
    val restrictedSettings = shouldShowRestrictedSettingsGuide(state)

    PdCard(modifier = modifier, title = stringResource(R.string.setup_checklist_title)) {
        Text(
            stringResource(R.string.setup_checklist_summary, completedCount, cards.size),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        settingsNotice?.let { message ->
            PdCalloutBox(sentence = message, tone = PdBadgeTone.Bad, announce = true)
        }
        // Drawn above the checklist rows so sideloaded Android 13+ installs see how to unlock
        // restricted settings before tapping Accessibility or Notification Listener.
        if (restrictedSettings) {
            RestrictedSettingsGuideCard()
        }
        cards.forEach { entry ->
            when {
                entry.completed -> SetupChecklistCompletedRow(entry.item)
                entry.item == SetupChecklistItem.ACCESSIBILITY ->
                    PdStatusBanner(
                        tone = PdBadgeTone.Bad,
                        title = stringResource(R.string.guard_off_title),
                        sentence = stringResource(R.string.guard_off_sentence),
                        announce = true,
                        action = {
                            PdPrimaryButton(
                                label = stringResource(R.string.guard_off_action),
                                onClick = {
                                    runCatching {
                                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                    }.onFailure {
                                        runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS)) }
                                    }
                                },
                            )
                        },
                    )
                entry.item == SetupChecklistItem.NOTIFICATIONS ->
                    PdStatusBanner(
                        tone = PdBadgeTone.Warn,
                        title = stringResource(R.string.guard_notifications_title),
                        sentence = stringResource(R.string.guard_notifications_sentence),
                        action = {
                            val runtimePermission = needsNotificationRuntimePermission(context)
                            PdPrimaryButton(
                                label =
                                    stringResource(
                                        if (runtimePermission) {
                                            R.string.guard_notifications_action
                                        } else {
                                            R.string.guard_notifications_settings_action
                                        },
                                    ),
                                onClick = {
                                    if (runtimePermission) {
                                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    } else {
                                        runCatching {
                                            context.startActivity(notificationSettingsIntent(context))
                                        }.onFailure {
                                            runCatching { context.startActivity(appDetailsIntent(context)) }
                                                .onFailure {
                                                    runCatching {
                                                        context.startActivity(Intent(Settings.ACTION_SETTINGS))
                                                    }
                                                }
                                        }
                                    }
                                },
                            )
                        },
                    )
                entry.item == SetupChecklistItem.USAGE_ACCESS ->
                    SetupChecklistConsentRow(
                        category = "usage",
                        titleRes = R.string.setup_checklist_usage_title,
                        sentenceRes = R.string.setup_checklist_usage_sentence,
                        statusRes = R.string.setup_checklist_usage_status,
                        actionRes = R.string.setup_checklist_usage_action,
                        onSettingsError = { settingsNotice = it },
                    )
                entry.item == SetupChecklistItem.NOTIFICATION_LISTENER ->
                    SetupChecklistConsentRow(
                        category = "notifications",
                        titleRes = R.string.setup_checklist_notification_listener_title,
                        sentenceRes = R.string.setup_checklist_notification_listener_sentence,
                        statusRes = R.string.setup_checklist_notification_listener_status,
                        actionRes = R.string.setup_checklist_notification_listener_action,
                        onSettingsError = { settingsNotice = it },
                    )
                entry.item == SetupChecklistItem.DEVICE_ADMIN ->
                    SetupChecklistDeviceAdminRow()
                entry.item == SetupChecklistItem.CALL_LOG ->
                    PdStatusBanner(
                        tone = PdBadgeTone.Warn,
                        title = stringResource(R.string.guard_call_log_title),
                        sentence =
                            stringResource(
                                if (callLogRequestFailed) {
                                    R.string.guard_call_log_request_failed
                                } else {
                                    R.string.guard_call_log_sentence
                                },
                            ),
                        action = {
                            PdPrimaryButton(
                                label = stringResource(R.string.guard_call_log_action),
                                onClick = {
                                    runCatching {
                                        callLogPermissionLauncher.launch(Manifest.permission.READ_CALL_LOG)
                                    }.onFailure {
                                        callLogRequestFailed = true
                                    }
                                },
                            )
                        },
                    )
                entry.item == SetupChecklistItem.FILE_SYSTEM ->
                    FileSystemPermissionCard(onReturn = refresh)
                entry.item == SetupChecklistItem.BATTERY_OPTIMIZATION ->
                    BatteryGuidance()
            }
        }
    }
}

internal fun readHomePermissionState(context: Context): HomePermissionState {
    val adminFacts =
        runCatching { UserSpaceAdminOffer.read(context) }.getOrElse {
            UserSpaceAdminOffer.Facts(isDeviceOwner = false, adminActive = false, hasPublishedPolicy = false)
        }
    val callLogAvailable =
        runCatching {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
        }.getOrDefault(false)
    val callLogGranted =
        runCatching {
            callLogAvailable &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) ==
                PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    return HomePermissionState(
        accessibilityGranted = readAccessibilityGranted(context),
        notificationsGranted = readNotificationsGranted(context),
        batteryUnrestricted = BatteryOptimization.read(context) == BatteryStanding.UNRESTRICTED,
        restrictedSettingsMayApply = InstallSource.restrictedSettingsMayApplyNow(context),
        callLogConsentOn =
            ConsentPreferences(context).categoryOptedIn(ConsentPreferences.CATEGORY_CALL_LOG),
        callLogGranted = callLogGranted,
        callLogAvailable = callLogAvailable,
        fileSystemConsentOn =
            ConsentPreferences(context).categoryOptedIn(ConsentPreferences.CATEGORY_FILE_SYSTEM),
        fileSystemGranted = StoragePermissions.isGranted(context),
        usageAccessGranted = CapabilityReporter.hasUsageAccess(context),
        notificationListenerGranted = CapabilityReporter.hasNotificationAccess(context),
        deviceAdminEligible = !adminFacts.isDeviceOwner,
        deviceAdminActive = adminFacts.adminActive,
    )
}

private fun readAccessibilityGranted(context: Context): Boolean =
    runCatching {
        val resolver = context.contentResolver
        AccessibilityState.isOn(
            Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
            Settings.Secure.getInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0),
        )
    }.getOrDefault(false)

private fun readNotificationsGranted(context: Context): Boolean =
    runCatching {
        val runtimeGranted =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        runtimeGranted && NotificationManagerCompat.from(context).areNotificationsEnabled()
    }.getOrDefault(false)

internal fun notificationSettingsIntent(context: Context): Intent =
    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(
        Settings.EXTRA_APP_PACKAGE,
        context.packageName,
    )
