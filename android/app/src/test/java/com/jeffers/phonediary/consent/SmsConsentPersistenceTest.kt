package com.jeffers.phonediary.consent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** SMS metadata and body consent use independent, durable category preferences. */
@RunWith(RobolectricTestRunner::class)
class SmsConsentPersistenceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun clear() {
        context
            .getSharedPreferences(ConsentPreferences.FILE, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun `both SMS decisions default to off`() {
        clear()
        val preferences = ConsentPreferences(context)

        assertFalse(preferences.smsMetadataOptedIn())
        assertFalse(preferences.smsTextOptedIn())
    }

    @Test
    fun `metadata and message body consent can be enabled independently`() {
        clear()
        val preferences = ConsentPreferences(context)

        preferences.setSmsMetadataOptedIn()
        assertTrue(preferences.smsMetadataOptedIn())
        assertFalse(preferences.smsTextOptedIn())

        preferences.setSmsTextOptedIn()
        assertTrue(preferences.smsMetadataOptedIn())
        assertTrue(preferences.smsTextOptedIn())
    }

    @Test
    fun `separate SMS decisions persist with their source and disclosure versions`() {
        clear()
        ConsentPreferences(context).apply {
            setSmsMetadataOptedIn(source = "metadata-settings", disclosureVersion = 3)
            setSmsTextOptedIn(source = "body-settings", disclosureVersion = 4)
        }

        val afterRestart = ConsentPreferences(context)
        assertTrue(afterRestart.smsMetadataOptedIn())
        assertTrue(afterRestart.smsTextOptedIn())
        assertEquals("metadata-settings", afterRestart.sourceFor(ConsentPreferences.CATEGORY_SMS_METADATA))
        assertEquals("body-settings", afterRestart.sourceFor(ConsentPreferences.CATEGORY_SMS_TEXT))
        assertEquals(3, afterRestart.categoryDisclosureVersion(ConsentPreferences.CATEGORY_SMS_METADATA))
        assertEquals(4, afterRestart.categoryDisclosureVersion(ConsentPreferences.CATEGORY_SMS_TEXT))

        val stored = context.getSharedPreferences(ConsentPreferences.FILE, Context.MODE_PRIVATE).all.keys
        assertTrue("category_consent:sms_metadata" in stored)
        assertTrue("category_consent:sms_text" in stored)
    }

    @Test
    fun `SMS category constants match the policy keys`() {
        assertEquals("sms_metadata", ConsentPreferences.CATEGORY_SMS_METADATA)
        assertEquals("sms_text", ConsentPreferences.CATEGORY_SMS_TEXT)
    }
}
