package com.jeffers.phonediary.consent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jeffers.phonediary.StoragePermissions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The `file_system` category is stored exactly like every other one, and defaults off.
 *
 * The point is not that SharedPreferences works; it is that this category did not get a
 * second store. A collector reads [ConsentPreferences.categoryOptedIn] through the same
 * key scheme as `call_log`, so the persistence proof is: a fresh install answers off, an
 * opt-in survives a *new* [ConsentPreferences] instance (the process restart the collector
 * sees), and revoking writes the off the gate reads.
 */
@RunWith(RobolectricTestRunner::class)
class FileSystemConsentPersistenceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun clear() {
        val preferences = context.getSharedPreferences(ConsentPreferences.FILE, Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
    }

    @Test
    fun `a fresh install has file system collection off`() {
        clear()
        assertFalse(
            "default off: a category that reads her files must be a decision, not a default",
            ConsentPreferences(context).categoryOptedIn(ConsentPreferences.CATEGORY_FILE_SYSTEM),
        )
    }

    @Test
    fun `an opt-in survives a new instance, which is what a collector sees after restart`() {
        clear()
        ConsentPreferences(context).setCategoryOptedIn(ConsentPreferences.CATEGORY_FILE_SYSTEM, source = "settings")

        val afterRestart = ConsentPreferences(context)
        assertTrue(afterRestart.categoryOptedIn(ConsentPreferences.CATEGORY_FILE_SYSTEM))
        assertEquals("settings", afterRestart.sourceFor(ConsentPreferences.CATEGORY_FILE_SYSTEM))
    }

    @Test
    fun `file system consent shares the key scheme of the other categories`() {
        clear()
        val preferences = ConsentPreferences(context)
        preferences.setCategoryOptedIn(ConsentPreferences.CATEGORY_FILE_SYSTEM)
        preferences.setCategoryOptedIn(ConsentPreferences.CATEGORY_CALL_LOG)

        val stored =
            context
                .getSharedPreferences(ConsentPreferences.FILE, Context.MODE_PRIVATE)
                .all
                .keys
        assertTrue("the named category is one preference per category", "category_consent:file_system" in stored)
        assertTrue("and it is the same scheme as an older one", "category_consent:call_log" in stored)
    }

    @Test
    fun `revoking writes the off that the collection gate reads`() {
        clear()
        val preferences = ConsentPreferences(context)
        preferences.setCategoryOptedIn(ConsentPreferences.CATEGORY_FILE_SYSTEM)
        assertTrue(preferences.categoryOptedIn(ConsentPreferences.CATEGORY_FILE_SYSTEM))

        preferences.revoke(ConsentPreferences.CATEGORY_FILE_SYSTEM)

        assertFalse(
            "a stop has to be visible to CollectionGate, which reads this same boolean",
            ConsentPreferences(context).categoryOptedIn(ConsentPreferences.CATEGORY_FILE_SYSTEM),
        )
    }

    @Test
    fun `the file system category name is the server's allowlist name`() {
        // The same string is a policy's required category, this phone's opt-in key and the
        // consent_category on its events; a rename here would be a category the server
        // refuses while the phone believes it consented.
        assertEquals("file_system", ConsentPreferences.CATEGORY_FILE_SYSTEM)
    }

    @Test
    fun `the consent plan asks for the storage grants and names the capability`() {
        val plan = ConsentPermissionPlan.forCategory(ConsentPreferences.CATEGORY_FILE_SYSTEM)
        assertEquals("file_system", plan.capability)
        if (StoragePermissions.allFilesSupported(android.os.Build.VERSION.SDK_INT)) {
            assertEquals(emptyList<String>(), plan.requiredRuntimePermissions)
            assertEquals("android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION", plan.settingsAction)
        } else {
            assertEquals(StoragePermissions.current(), plan.requiredRuntimePermissions)
        }
    }
}
