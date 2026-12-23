package com.jeffers.phonediary

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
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
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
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
}
