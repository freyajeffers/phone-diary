package com.jeffers.phonediary

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.jeffers.phonediary.consent.ConsentPreferences

/**
 * Which Android storage permissions the `file_system` category needs, as a pure value.
 *
 * Android 13 (API 33) split the one `READ_EXTERNAL_STORAGE` grant into three media grants
 * (`READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, `READ_MEDIA_AUDIO`), and the old name still
 * exists below it. The app's `minSdk` is 33, but a build installed on an older image is the
 * case this still answers correctly: the manifest declares the legacy name with
 * `maxSdkVersion="32"` so it is never requested where Android would refuse it, and this
 * object is where "which set does this SDK need" is decided once rather than at each call.
 *
 * From API 30 the all-files grant (`MANAGE_EXTERNAL_STORAGE`) is what actually covers the
 * whole shared storage tree, Downloads, Documents and the media collections. It is not a
 * runtime permission: Android grants it only from the "All files access" switch on this
 * app's page in Settings, so [isGranted] asks [Environment] rather than
 * `checkSelfPermission`, and the consent screen opens that page instead of a dialog. The
 * media grants are kept beside it because an image below API 30 has no all-files grant to
 * give, and because the consent planner still names what a prompt would ask for.
 *
 * Pure on purpose: the permission set is what the consent screen, the guard banner and
 * the tests all have to agree on, and a decision made inside a composable can only be
 * checked by rendering it.
 */
internal object StoragePermissions {
    const val READ_EXTERNAL_STORAGE = "android.permission.READ_EXTERNAL_STORAGE"
    const val READ_MEDIA_IMAGES = "android.permission.READ_MEDIA_IMAGES"
    const val READ_MEDIA_VIDEO = "android.permission.READ_MEDIA_VIDEO"
    const val READ_MEDIA_AUDIO = "android.permission.READ_MEDIA_AUDIO"
    const val MANAGE_EXTERNAL_STORAGE = "android.permission.MANAGE_EXTERNAL_STORAGE"

    /** The granular grants Android 13+ asks for, in the order the prompt shows them. */
    val MEDIA_PERMISSIONS: List<String> = listOf(READ_MEDIA_IMAGES, READ_MEDIA_VIDEO, READ_MEDIA_AUDIO)

    /** The one grant older images have, and the only one they know. */
    val LEGACY_PERMISSIONS: List<String> = listOf(READ_EXTERNAL_STORAGE)

    /**
     * The permissions to request on [sdkInt] as a runtime prompt.
     *
     * `>=` rather than `==` TIRAMISU: API 34+ kept the granular names and removed the
     * legacy one, so an exact match would return the legacy name on Android 14 and the
     * prompt would be refused wholesale.
     *
     * This is deliberately not the all-files grant: that one cannot be requested, only
     * sent the user to Settings for ([allFilesSettingsIntent]).
     */
    fun forSdk(sdkInt: Int): List<String> =
        when {
            sdkInt >= Build.VERSION_CODES.TIRAMISU -> MEDIA_PERMISSIONS
            else -> LEGACY_PERMISSIONS
        }

    /** The permissions to request on the phone this code is running on. */
    fun current(): List<String> = forSdk(Build.VERSION.SDK_INT)

    /**
     * Whether this phone can hold the all-files grant at all.
     *
     * API 30 is where `MANAGE_EXTERNAL_STORAGE` exists. Below it the legacy read grant is
     * the whole story, so a caller must ask this before it offers the Settings page.
     */
    fun allFilesSupported(sdkInt: Int): Boolean = sdkInt >= Build.VERSION_CODES.R

    /** [allFilesSupported] for the phone this code is running on. */
    fun allFilesSupported(): Boolean = allFilesSupported(Build.VERSION.SDK_INT)

    /**
     * Whether the all-files grant is held, decided by the platform's own answer.
     *
     * Not a self-permission check: `MANAGE_EXTERNAL_STORAGE` is an app-op backed special
     * access, and `checkSelfPermission` reports it granted on the strength of the
     * declaration alone on some images. [Environment.isExternalStorageManager] is the
     * answer Settings itself displays.
     */
    fun hasAllFilesAccess(): Boolean = runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)

    /**
     * Whether the `file_system` category's access is held: the all-files grant where the
     * platform has it, the SDK's read grant below that.
     *
     * One function so the consent screen, the home banner and the collector cannot
     * disagree about what "granted" means.
     */
    fun isGranted(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Boolean =
        decide(
            sdkInt = sdkInt,
            hasAllFiles = hasAllFilesAccess(),
            hasRuntimeRead = {
                current().all { permission ->
                    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
                }
            },
        )

    /**
     * The grant decision, with the platform reads passed in so every branch has a test.
     *
     * On API 30+ the all-files grant decides on its own: holding the media read while
     * Downloads and Documents stay unreadable is exactly the state this card exists to
     * end, so it must not count as granted. Below API 30 there is no all-files grant and
     * the SDK's read permission is the whole answer.
     */
    fun decide(
        sdkInt: Int,
        hasAllFiles: Boolean,
        hasRuntimeRead: () -> Boolean,
    ): Boolean =
        if (allFilesSupported(sdkInt)) {
            hasAllFiles
        } else {
            hasRuntimeRead()
        }

    /**
     * The Settings page that shows the all-files switch for this app.
     *
     * `ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION` opens this app's own entry; the
     * generic `ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION` is the fallback for an image
     * whose app-scoped page does not resolve. The caller starts it; this object has no
     * context and no business opening anything.
     */
    fun allFilesSettingsIntent(packageName: String): android.content.Intent =
        android.content.Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).setData(
            android.net.Uri.fromParts("package", packageName, null),
        )

    fun allFilesSettingsFallbackIntent(): android.content.Intent =
        android.content.Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)

    /**
     * The Settings action string to open for [category], given the plan's own action.
     *
     * The file category is the one whose switch is not a permission dialog: the plan names
     * the all-files page, and this keeps the value in the same place as the intent builders
     * so a test can pin it without a composable.
     */
    fun settingsActionFor(
        category: String,
        planned: String,
    ): String =
        if (category == ConsentPreferences.CATEGORY_FILE_SYSTEM) {
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION
        } else {
            planned
        }

    /** What the card's one button should do next. */
    enum class Next {
        /** Ask Android for the missing permissions. */
        ASK,

        /** The ask can no longer show a dialog; reopen this app's settings page instead. */
        OPEN_SETTINGS,
    }

    /**
     * The next step after a refusal.
     *
     * `shouldShowRequestPermissionRationale` is false in two different situations: before
     * the first ask, and after the user refused with "don't ask again". Only the second is
     * permanent, so the answer depends on whether we have asked before
     * ([askedBefore], remembered by the caller) as well as on the rationale flag.
     * [showsRationale] is true while Android would still show the dialog.
     */
    fun next(
        askedBefore: Boolean,
        showsRationale: Boolean,
    ): Next = if (askedBefore && !showsRationale) Next.OPEN_SETTINGS else Next.ASK
}
