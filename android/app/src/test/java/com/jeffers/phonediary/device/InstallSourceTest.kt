package com.jeffers.phonediary.device

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When Android 13's restricted settings can stand between a child and the switch.
 *
 * The platform answer depends on which installer put the app on the phone: the Play Store
 * is exempt, and everything else — F-Droid, a browser, a file manager, `adb install` —
 * produces an app whose Accessibility and Notification-access switches are greyed out
 * until the user allows restricted settings once, in App info. There is no public API that
 * answers "has that been allowed yet", so the guide is shown while the switch is off and
 * the installer is not Play; its own copy is conditional for exactly that reason.
 */
class InstallSourceTest {
    @Test
    fun `before Android 13 restricted settings do not exist`() {
        assertFalse(InstallSource.restrictedSettingsMayApply(sdkInt = 32, installerPackage = "org.fdroid.fdroid"))
    }

    @Test
    fun `the play store is the exempt installer`() {
        assertFalse(InstallSource.restrictedSettingsMayApply(sdkInt = 33, installerPackage = InstallSource.PLAY_STORE))
        assertFalse(InstallSource.restrictedSettingsMayApply(sdkInt = 36, installerPackage = InstallSource.PLAY_STORE))
    }

    @Test
    fun `a sideload may be restricted`() {
        assertTrue(InstallSource.restrictedSettingsMayApply(sdkInt = 33, installerPackage = "org.fdroid.fdroid"))
    }

    @Test
    fun `an unknown installer is treated as a sideload`() {
        // A record with no installer is what `adb install` and most file managers leave
        // behind. Treating "unknown" as Play would hide the one guide that makes the switch
        // reachable, which is the failure this card exists to end.
        assertTrue(InstallSource.restrictedSettingsMayApply(sdkInt = 34, installerPackage = null))
        assertTrue(InstallSource.restrictedSettingsMayApply(sdkInt = 34, installerPackage = ""))
    }

    @Test
    fun `only the F-Droid client gets the F-Droid update card`() {
        assertTrue(InstallSource.isFdroidInstall(InstallSource.FDROID))
        assertFalse("Play owns updates on a Play install", InstallSource.isFdroidInstall(InstallSource.PLAY_STORE))
        assertFalse("adb install is not F-Droid", InstallSource.isFdroidInstall(null))
        assertFalse("an empty installer is not F-Droid", InstallSource.isFdroidInstall(""))
        assertFalse("another updater is not F-Droid", InstallSource.isFdroidInstall("com.example.updater"))
    }
}
