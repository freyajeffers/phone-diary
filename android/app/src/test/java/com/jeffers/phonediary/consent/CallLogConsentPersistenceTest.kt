package com.jeffers.phonediary.consent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CallLogConsentPersistenceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun clear() {
        context
            .getSharedPreferences(ConsentPreferences.FILE, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun `call log is off on a fresh install`() {
        clear()

        assertEquals("call_log", ConsentPreferences.CATEGORY_CALL_LOG)
        assertFalse(ConsentPreferences(context).categoryOptedIn(ConsentPreferences.CATEGORY_CALL_LOG))
    }

    @Test
    fun `call log opt in survives a new preferences instance`() {
        clear()
        ConsentPreferences(context).setCategoryOptedIn(
            ConsentPreferences.CATEGORY_CALL_LOG,
            source = "settings",
            disclosureVersion = 2,
        )

        val afterRestart = ConsentPreferences(context)
        assertTrue(afterRestart.categoryOptedIn(ConsentPreferences.CATEGORY_CALL_LOG))
        assertEquals("settings", afterRestart.sourceFor(ConsentPreferences.CATEGORY_CALL_LOG))
        assertEquals(2, afterRestart.categoryDisclosureVersion(ConsentPreferences.CATEGORY_CALL_LOG))
    }

    @Test
    fun `call log opt out survives a new preferences instance`() {
        clear()
        val preferences = ConsentPreferences(context)
        preferences.setCategoryOptedIn(ConsentPreferences.CATEGORY_CALL_LOG)
        preferences.revoke(ConsentPreferences.CATEGORY_CALL_LOG)

        val afterRestart = ConsentPreferences(context)
        assertFalse(afterRestart.categoryOptedIn(ConsentPreferences.CATEGORY_CALL_LOG))
        assertEquals("revoked on the phone", afterRestart.sourceFor(ConsentPreferences.CATEGORY_CALL_LOG))
    }
}
