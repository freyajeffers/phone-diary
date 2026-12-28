package com.jeffers.phonediary

import android.content.Context
import android.content.Intent
import android.provider.Settings

/**
 * Builds and launches the Android Settings intent for a consent category.
 *
 * `ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION` requires a `package:` data URI; starting a
 * bare `Intent(action)` without one throws `ActivityNotFoundException` on Android 11+. This
 * routes that action through [StoragePermissions.allFilesSettingsIntent] with a fallback to
 * [StoragePermissions.allFilesSettingsFallbackIntent] when an image does not resolve the
 * app-scoped page.
 */
internal object ConsentSettingsLauncher {
    private const val OPEN_FAILED_MESSAGE =
        "Android could not open the settings page for this permission. " +
            "Open Settings manually and try again."

    fun intentsFor(
        category: String,
        plannedAction: String,
        packageName: String,
    ): List<Intent> {
        val action = StoragePermissions.settingsActionFor(category, plannedAction)
        return if (action == Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION) {
            listOf(
                StoragePermissions.allFilesSettingsIntent(packageName),
                StoragePermissions.allFilesSettingsFallbackIntent(),
            )
        } else {
            listOf(Intent(action))
        }
    }

    fun open(
        context: Context,
        category: String,
        plannedAction: String,
        starter: (Intent) -> Unit = { intent -> context.startActivity(intent) },
    ): Boolean =
        intentsFor(category, plannedAction, context.packageName).any { intent ->
            runCatching {
                starter(intent)
                true
            }.getOrDefault(false)
        }

    fun failureMessage(opened: Boolean): String? = if (opened) null else OPEN_FAILED_MESSAGE
}
