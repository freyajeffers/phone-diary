package com.jeffers.phonediary.device

import android.content.Context
import android.os.Build

/**
 * Where this copy of the app came from, and therefore whether Android 13 hides the switches.
 *
 * Android 13 added *restricted settings*: an app installed by anything other than the Play
 * Store cannot be given Accessibility or Notification access until the user allows it once,
 * in App info → ⋮ → Allow restricted settings. The app discovers this the way the person
 * holding the phone does — the switch is greyed out and nothing explains why. F-Droid
 * installs are on the wrong side of this line, and F-Droid is the distribution channel this
 * app actually uses.
 *
 * The platform exposes no "has it been allowed yet" query, so the guide is shown while the
 * switch is off and the installer is not Play; its own copy is conditional for that reason.
 */
object InstallSource {
    /** The one installer Android exempts from restricted settings. */
    const val PLAY_STORE = "com.android.vending"

    /** The F-Droid client, the only installer this app's updater is built for. */
    const val FDROID = "org.fdroid.fdroid"

    /** Restricted settings arrived with Android 13 (API 33). */
    private const val RESTRICTED_SETTINGS_SDK = 33

    /**
     * The decision, as a value.
     *
     * A missing installer is a sideload (`adb install`, most file managers) and is treated
     * as restricted. Reading "unknown" as the Play Store would hide the one guide that makes
     * the switch reachable, which is the failure this exists to fix.
     */
    fun restrictedSettingsMayApply(
        sdkInt: Int,
        installerPackage: String?,
    ): Boolean {
        if (sdkInt < RESTRICTED_SETTINGS_SDK) return false
        return installerPackage != PLAY_STORE
    }

    /** The installer of record, or null when the platform does not know one. */
    fun installingPackage(context: Context): String? {
        val installer =
            runCatching {
                context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName
            }.getOrNull()
        return installer
    }

    fun restrictedSettingsMayApplyNow(context: Context): Boolean {
        val restricted = restrictedSettingsMayApply(Build.VERSION.SDK_INT, installingPackage(context))
        return restricted
    }

    /**
     * True only when the F-Droid client put this app on the phone.
     *
     * The update card is an F-Droid card: it reads F-Droid's signed index and offers a build
     * from that repository. On a Play install the Play Store owns updates, and on `adb install`
     * or a file-manager install there is no F-Droid client to have installed the app, so there
     * is no such channel to show. An unknown installer is not F-Droid and shows nothing rather
     * than a card for a repository the phone is not using.
     */
    fun isFdroidInstall(installerPackage: String?): Boolean = installerPackage == FDROID

    /** The installer of record, read as the distribution decision for the update card. */
    fun isFdroidInstallNow(context: Context): Boolean = isFdroidInstall(installingPackage(context))
}
