package com.jeffers.phonediary

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The all-files Settings hand-off, checked against the real [android.content.Intent].
 *
 * Kept apart from [StoragePermissionsTest] because that suite is plain JUnit: it asserts the
 * pure decisions (which grant counts, which SDK), and the stubbed `android.content.Intent`
 * on the JVM throws on `setData`. This one needs the platform classes Robolectric provides
 * to prove the intent actually addresses this app's page rather than the generic list.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class StorageSettingsIntentTest {
    @Test
    fun `the all-files settings intent addresses this app's own page`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val intent = StoragePermissions.allFilesSettingsIntent(context.packageName)

        assertEquals("android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION", intent.action)
        assertEquals("package", intent.data?.scheme)
        assertEquals(context.packageName, intent.data?.schemeSpecificPart)
    }

    @Test
    fun `the fallback is the image-wide list, for an image without the scoped page`() {
        assertEquals(
            "android.settings.MANAGE_ALL_FILES_ACCESS_PERMISSION",
            StoragePermissions.allFilesSettingsFallbackIntent().action,
        )
    }

    @Test
    fun `consent settings launcher pairs the app-scoped all-files intent with the fallback`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val intents =
            ConsentSettingsLauncher.intentsFor(
                category = "file_system",
                plannedAction = "android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION",
                packageName = context.packageName,
            )

        assertEquals(2, intents.size)
        assertEquals("android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION", intents[0].action)
        assertEquals("package", intents[0].data?.scheme)
        assertEquals(context.packageName, intents[0].data?.schemeSpecificPart)
        assertEquals("android.settings.MANAGE_ALL_FILES_ACCESS_PERMISSION", intents[1].action)
        assertNull(intents[1].data)
    }

    @Test
    fun `consent settings launcher keeps other special-access categories on their planned action`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val intents =
            ConsentSettingsLauncher.intentsFor(
                category = "usage",
                plannedAction = "android.settings.USAGE_ACCESS_SETTINGS",
                packageName = context.packageName,
            )

        assertEquals(1, intents.size)
        assertEquals("android.settings.USAGE_ACCESS_SETTINGS", intents[0].action)
        assertNull(intents[0].data)
    }

    @Test
    fun `consent settings launcher falls back when the app-scoped page does not resolve`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val attempted = mutableListOf<String?>()

        val opened =
            ConsentSettingsLauncher.open(
                context = context,
                category = "file_system",
                plannedAction = "android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION",
                starter = { intent ->
                    attempted += intent.action
                    if (intent.action == "android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION") {
                        throw ActivityNotFoundException("no app-scoped page")
                    }
                },
            )

        assertTrue(opened)
        assertEquals(
            listOf(
                "android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION",
                "android.settings.MANAGE_ALL_FILES_ACCESS_PERMISSION",
            ),
            attempted,
        )
        assertNull(ConsentSettingsLauncher.failureMessage(opened))
    }

    @Test
    fun `consent settings launcher returns false instead of crashing when no settings page resolves`() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        val opened =
            ConsentSettingsLauncher.open(
                context = context,
                category = "file_system",
                plannedAction = "android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION",
                starter = { throw ActivityNotFoundException("missing settings activity") },
            )

        assertFalse(opened)
        assertNotNull(ConsentSettingsLauncher.failureMessage(opened))
    }
}
