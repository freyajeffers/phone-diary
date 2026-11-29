package com.jeffers.phonediary.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Android 12+ reads dataExtractionRules instead of the old backup rules. A phone
 * that is allowed to cloud-backup or cable-copy this app's SharedPreferences
 * leaks the paired identity and the local capture settings off the device,
 * whatever the in-app privacy copy promises.
 */
class DataExtractionRulesTest {
    private val rules = File("src/main/res/xml/data_extraction_rules.xml")

    @Test
    fun `rules file exists and excludes both cloud and device transfer`() {
        assertTrue("dataExtractionRules resource is missing", rules.exists())
        val xml = rules.readText()
        assertTrue(xml.contains("<cloud-backup>"))
        assertTrue(xml.contains("<device-transfer>"))
        for (domain in listOf("sharedpref", "database", "file", "root")) {
            assertTrue(
                "$domain must be excluded from cloud backup",
                Regex("""<exclude\s+domain="$domain"[^>]*/>""").containsMatchIn(xml),
            )
            assertTrue(
                "$domain must be excluded from device transfer",
                xml.indexOf("<device-transfer>") < xml.lastIndexOf("""domain="$domain""""),
            )
        }
        assertFalse("no include rules", xml.contains("<include"))
    }

    @Test
    fun `manifest points at the rules`() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(
            manifest.contains("android:dataExtractionRules=\"@xml/data_extraction_rules\""),
        )
    }
}
