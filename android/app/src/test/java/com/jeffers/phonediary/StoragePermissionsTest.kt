package com.jeffers.phonediary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The SDK split of the storage permission, and the one button that follows from it.
 *
 * These are the parts of the file-system card a JVM test can actually decide: which
 * permission names Android 13+ knows versus an older image, and when a refusal is
 * permanent rather than merely repeated. The card that draws them is checked by its own
 * source contract, because there is no Compose test runtime for permission dialogs.
 */
class StoragePermissionsTest {
    @Test
    fun `android 13 and later ask for the three granular media grants`() {
        assertEquals(
            listOf(
                "android.permission.READ_MEDIA_IMAGES",
                "android.permission.READ_MEDIA_VIDEO",
                "android.permission.READ_MEDIA_AUDIO",
            ),
            StoragePermissions.forSdk(33),
        )
        // Later releases kept the granular names and removed the legacy one: an exact
        // match on 33 would hand Android 14 a permission it no longer defines.
        assertEquals(StoragePermissions.MEDIA_PERMISSIONS, StoragePermissions.forSdk(34))
        assertEquals(StoragePermissions.MEDIA_PERMISSIONS, StoragePermissions.forSdk(36))
    }

    @Test
    fun `a legacy image asks only for external storage`() {
        assertEquals(
            listOf("android.permission.READ_EXTERNAL_STORAGE"),
            StoragePermissions.forSdk(32),
        )
        assertEquals(
            listOf("android.permission.READ_EXTERNAL_STORAGE"),
            StoragePermissions.forSdk(29),
        )
    }

    @Test
    fun `the split is exactly at api 33`() {
        assertEquals(StoragePermissions.LEGACY_PERMISSIONS, StoragePermissions.forSdk(32))
        assertEquals(StoragePermissions.MEDIA_PERMISSIONS, StoragePermissions.forSdk(33))
    }

    @Test
    fun `a first refusal is asked again and a permanent one becomes a settings link`() {
        // Never asked: the rationale flag is false too, and the dialog would still show.
        assertEquals(
            StoragePermissions.Next.ASK,
            StoragePermissions.next(askedBefore = false, showsRationale = false),
        )
        // Asked once and refused with "ask again": Android still shows the dialog.
        assertEquals(
            StoragePermissions.Next.ASK,
            StoragePermissions.next(askedBefore = true, showsRationale = true),
        )
        // Asked once and refused for good: no dialog will ever appear again.
        assertEquals(
            StoragePermissions.Next.OPEN_SETTINGS,
            StoragePermissions.next(askedBefore = true, showsRationale = false),
        )
    }

    @Test
    fun `all-files access is the grant where the platform has it, and the read grant below it`() {
        // API 30+: the all-files grant alone decides. Holding the media read while
        // Downloads and Documents stay unreadable must not count as granted.
        assertTrue(StoragePermissions.decide(sdkInt = 33, hasAllFiles = true, hasRuntimeRead = { false }))
        assertEquals(false, StoragePermissions.decide(sdkInt = 33, hasAllFiles = false, hasRuntimeRead = { true }))
        assertEquals(false, StoragePermissions.decide(sdkInt = 30, hasAllFiles = false, hasRuntimeRead = { true }))
        // Below API 30 there is no all-files grant to give: the read permission is the
        // whole answer, and the all-files flag is ignored rather than trusted.
        assertTrue(StoragePermissions.decide(sdkInt = 29, hasAllFiles = false, hasRuntimeRead = { true }))
        assertEquals(false, StoragePermissions.decide(sdkInt = 29, hasAllFiles = true, hasRuntimeRead = { false }))
        // The support floor itself is API 30, not 29.
        assertEquals(false, StoragePermissions.allFilesSupported(29))
        assertTrue(StoragePermissions.allFilesSupported(30))
        assertTrue(StoragePermissions.allFilesSupported(36))
    }

    @Test
    fun `the manifest declares every permission the plan can request and caps the legacy one`() {
        val manifest = mainSource("AndroidManifest.xml")
        StoragePermissions.MEDIA_PERMISSIONS.forEach { permission ->
            val name = permission.substringAfterLast('.')
            assertTrue("the manifest must declare $name", manifest.contains("android:name=\"$permission\""))
        }
        assertTrue(
            "READ_EXTERNAL_STORAGE must be capped at 32, or Android 13+ refuses it",
            Regex(
                "<uses-permission\\s+android:name=\"android\\.permission\\.READ_EXTERNAL_STORAGE\"" +
                    "\\s+android:maxSdkVersion=\"32\"\\s*/>",
            ).containsMatchIn(manifest),
        )
        // The all-files declaration is what makes the Settings switch grantable at all;
        // without it the inventory silently shrinks to the media collections.
        assertTrue(
            "the manifest must declare MANAGE_EXTERNAL_STORAGE",
            manifest.contains("android:name=\"android.permission.MANAGE_EXTERNAL_STORAGE\""),
        )
    }

    @Test
    fun `the file category opens the all-files page, and every other category keeps its plan's action`() {
        // The file switch lives on Android's all-files page, not in a runtime dialog; the
        // other special-access categories (usage, accessibility, notifications) keep the
        // page their own plan names.
        assertEquals(
            "android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION",
            StoragePermissions.settingsActionFor("file_system", "android.settings.USAGE_ACCESS_SETTINGS"),
        )
        assertEquals(
            "android.settings.USAGE_ACCESS_SETTINGS",
            StoragePermissions.settingsActionFor("usage", "android.settings.USAGE_ACCESS_SETTINGS"),
        )
        assertEquals(
            "android.settings.ACCESSIBILITY_SETTINGS",
            StoragePermissions.settingsActionFor("screen", "android.settings.ACCESSIBILITY_SETTINGS"),
        )
    }
}
