package com.jeffers.phonediary

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.jeffers.phonediary.admin.UserSpaceAdminOffer
import com.jeffers.phonediary.consent.ConsentPermissionPlan
import com.jeffers.phonediary.consent.ConsentPreferences
import com.jeffers.phonediary.ui.PdBadgeTone
import com.jeffers.phonediary.ui.PdConsentCard
import com.jeffers.phonediary.ui.PdPrimaryButton
import com.jeffers.phonediary.ui.PdStatusBanner

/**
 * Renders a completed checklist item as a checked, read-only consent card so the parent can see
 * progress as items are granted before the entire checklist hides automatically.
 */
@Composable
internal fun SetupChecklistCompletedRow(item: SetupChecklistItem) {
    val titleRes =
        when (item) {
            SetupChecklistItem.NOTIFICATIONS -> R.string.setup_checklist_notifications_label
            SetupChecklistItem.ACCESSIBILITY -> R.string.setup_checklist_accessibility_label
            SetupChecklistItem.USAGE_ACCESS -> R.string.setup_checklist_usage_title
            SetupChecklistItem.NOTIFICATION_LISTENER -> R.string.setup_checklist_notification_listener_title
            SetupChecklistItem.DEVICE_ADMIN -> R.string.user_admin_title
            SetupChecklistItem.CALL_LOG -> R.string.consent_call_log_label
            SetupChecklistItem.FILE_SYSTEM -> R.string.setup_checklist_file_system_label
            SetupChecklistItem.BATTERY_OPTIMIZATION -> R.string.setup_checklist_battery_label
        }
    val bodyRes =
        when (item) {
            SetupChecklistItem.NOTIFICATIONS -> R.string.guard_notifications_sentence
            SetupChecklistItem.ACCESSIBILITY -> R.string.guard_off_sentence
            SetupChecklistItem.USAGE_ACCESS -> R.string.setup_checklist_usage_sentence
            SetupChecklistItem.NOTIFICATION_LISTENER -> R.string.setup_checklist_notification_listener_sentence
            SetupChecklistItem.DEVICE_ADMIN -> R.string.user_admin_sentence
            SetupChecklistItem.CALL_LOG -> R.string.guard_call_log_sentence
            SetupChecklistItem.FILE_SYSTEM -> R.string.guard_file_system_sentence
            SetupChecklistItem.BATTERY_OPTIMIZATION -> R.string.battery_guidance_sentence
        }
    val statusRes =
        when (item) {
            SetupChecklistItem.DEVICE_ADMIN -> R.string.setup_checklist_device_admin_done
            SetupChecklistItem.BATTERY_OPTIMIZATION -> R.string.setup_checklist_battery_done
            else -> R.string.setup_checklist_item_done
        }
    PdConsentCard(
        title = stringResource(titleRes),
        body = stringResource(bodyRes),
        status = stringResource(statusRes),
        checked = true,
        actionLabel = null,
    )
}

/**
 * Opt-in checklist row for Usage Access and Notification Listener.
 *
 * Available immediately on the Home tab even before the first policy sync populates
 * `PolicyStore.requiredCategories()`. Tapping records explicit local opt-in for the category
 * and opens the matching Android Settings page via [ConsentSettingsLauncher].
 */
@Composable
internal fun SetupChecklistConsentRow(
    category: String,
    titleRes: Int,
    sentenceRes: Int,
    statusRes: Int,
    actionRes: Int,
    onSettingsError: (String?) -> Unit,
) {
    val context = LocalContext.current
    PdConsentCard(
        title = stringResource(titleRes),
        body = stringResource(sentenceRes),
        status = stringResource(statusRes),
        checked = false,
        actionLabel = stringResource(actionRes),
        onAction = {
            onSettingsError(openConsentSettingsFromChecklist(context, category))
        },
    )
}

/**
 * Device Admin checklist row for non-Device-Owner devices, launching
 * [UserSpaceAdminOffer.activationIntent] directly.
 */
@Composable
internal fun SetupChecklistDeviceAdminRow() {
    val context = LocalContext.current
    PdConsentCard(
        title = stringResource(R.string.user_admin_title),
        body = stringResource(R.string.user_admin_sentence),
        status = stringResource(R.string.setup_checklist_device_admin_status),
        checked = false,
        actionLabel = stringResource(R.string.user_admin_action),
        onAction = {
            runCatching { context.startActivity(UserSpaceAdminOffer.activationIntent(context)) }
        },
    )
}

/**
 * The file-access prompt for the `file_system` category, with Android's own two answers.
 */
@Composable
internal fun FileSystemPermissionCard(onReturn: () -> Unit) {
    val context = LocalContext.current
    val askedPreferences =
        remember(context) {
            context.getSharedPreferences(STORAGE_PROMPT_PREFS, Context.MODE_PRIVATE)
        }
    var askedBefore by
        remember {
            mutableStateOf(askedPreferences.getBoolean(KEY_STORAGE_PERMISSION_ASKED, false))
        }
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            onReturn()
        }

    val runtimeMissing =
        StoragePermissions.current().filter { permission ->
            ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED
        }
    val activity = context as? Activity
    val showsRationale =
        activity != null &&
            runtimeMissing.any { permission ->
                ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)
            }
    val openSettings = StoragePermissions.next(askedBefore = askedBefore, showsRationale = showsRationale)
    val needsAllFiles = StoragePermissions.allFilesSupported() && !StoragePermissions.hasAllFilesAccess()

    PdStatusBanner(
        tone = PdBadgeTone.Warn,
        title = stringResource(R.string.guard_file_system_title),
        sentence = stringResource(R.string.guard_file_system_sentence),
        action = {
            PdPrimaryButton(
                label =
                    stringResource(
                        when {
                            needsAllFiles -> R.string.guard_file_system_all_files_action
                            openSettings == StoragePermissions.Next.OPEN_SETTINGS ->
                                R.string.guard_file_system_settings_action
                            else -> R.string.guard_file_system_action
                        },
                    ),
                onClick = {
                    when {
                        needsAllFiles -> {
                            val intent =
                                StoragePermissions.allFilesSettingsIntent(context.packageName)
                            runCatching { context.startActivity(intent) }
                                .onFailure {
                                    runCatching {
                                        context.startActivity(StoragePermissions.allFilesSettingsFallbackIntent())
                                    }
                                }
                        }
                        openSettings == StoragePermissions.Next.OPEN_SETTINGS -> {
                            runCatching { context.startActivity(appDetailsIntent(context)) }
                                .onFailure {
                                    runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS)) }
                                }
                        }
                        else -> {
                            askedPreferences.edit().putBoolean(KEY_STORAGE_PERMISSION_ASKED, true).apply()
                            askedBefore = true
                            launcher.launch(runtimeMissing.toTypedArray())
                        }
                    }
                },
            )
        },
    )
}

internal fun openConsentSettingsFromChecklist(
    context: Context,
    category: String,
): String? {
    val plan = runCatching { ConsentPermissionPlan.forCategory(category) }.getOrNull() ?: return null
    val action = plan.settingsAction ?: return null
    ConsentPreferences(context).setCategoryOptedIn(category, source = "home_checklist")
    val opened = ConsentSettingsLauncher.open(context, category, action)
    return ConsentSettingsLauncher.failureMessage(opened)
}

/** This app's own page in Android's settings, where a permanently denied permission is reopened. */
internal fun appDetailsIntent(context: Context): Intent =
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
        .setData(Uri.parse("package:${context.packageName}"))

internal fun needsNotificationRuntimePermission(context: Context): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED

/** One preference, so the card can tell "never asked" from "asked and refused for good". */
private const val STORAGE_PROMPT_PREFS = "storage_prompt"
private const val KEY_STORAGE_PERMISSION_ASKED = "storage_permission_asked"
