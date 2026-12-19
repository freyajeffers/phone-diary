package com.jeffers.phonediary

import android.os.Build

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
 * Pure on purpose: the permission set is what the consent screen, the guard banner and
 * the tests all have to agree on, and a decision made inside a composable can only be
 * checked by rendering it.
 */
internal object StoragePermissions {
    const val READ_EXTERNAL_STORAGE = "android.permission.READ_EXTERNAL_STORAGE"
    const val READ_MEDIA_IMAGES = "android.permission.READ_MEDIA_IMAGES"
    const val READ_MEDIA_VIDEO = "android.permission.READ_MEDIA_VIDEO"
    const val READ_MEDIA_AUDIO = "android.permission.READ_MEDIA_AUDIO"

    /** The granular grants Android 13+ asks for, in the order the prompt shows them. */
    val MEDIA_PERMISSIONS: List<String> = listOf(READ_MEDIA_IMAGES, READ_MEDIA_VIDEO, READ_MEDIA_AUDIO)

    /** The one grant older images have, and the only one they know. */
    val LEGACY_PERMISSIONS: List<String> = listOf(READ_EXTERNAL_STORAGE)

    /**
     * The permissions to request on [sdkInt].
     *
     * `>=` rather than `==` TIRAMISU: API 34+ kept the granular names and removed the
     * legacy one, so an exact match would return the legacy name on Android 14 and the
     * prompt would be refused wholesale.
     */
    fun forSdk(sdkInt: Int): List<String> =
        when {
            sdkInt >= Build.VERSION_CODES.TIRAMISU -> MEDIA_PERMISSIONS
            else -> LEGACY_PERMISSIONS
        }

    /** The permissions to request on the phone this code is running on. */
    fun current(): List<String> = forSdk(Build.VERSION.SDK_INT)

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
