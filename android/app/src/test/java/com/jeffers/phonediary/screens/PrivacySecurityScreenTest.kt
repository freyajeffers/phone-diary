package com.jeffers.phonediary.screens

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.moduleResFile
import com.jeffers.phonediary.pairedHomeSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract tests for the offline Privacy & Security hub in the Android About tab.
 *
 * Mirrors [LicenceAttributionTest]: verifies that the card is drawn beside [LicenceCard]
 * in [PairedAboutTab], reads all text from local string resources (no WebView or network),
 * uses the secure scrollable dialog pattern, and ships complete en/es copy free of raw
 * technical threat codes or internal host details.
 */
class PrivacySecurityScreenTest {
    private val requiredStrings =
        listOf(
            "privacy_security_title",
            "privacy_security_sentence",
            "privacy_security_open",
            "privacy_security_dialog_title",
            "privacy_security_close",
            "privacy_security_tab_privacy",
            "privacy_security_tab_security",
            "privacy_security_tab_limits",
            "privacy_security_privacy_body",
            "privacy_security_security_body",
            "privacy_security_limits_body",
        )

    private val bannedJargon =
        listOf(
            Regex("""\bADV-\d+\b"""),
            Regex("""\bECDSA\s+P-256\b""", RegexOption.IGNORE_CASE),
            Regex("""\bEd25519\b""", RegexOption.IGNORE_CASE),
            Regex("""\bWITNESS_ABSENT\b"""),
            Regex("""\bRELEASE_UNREPORTED\b"""),
            Regex("""\bWORM\b"""),
            Regex("""\bPBKDF2\b""", RegexOption.IGNORE_CASE),
            Regex("""\bREAD_SENSITIVE_DATA\b"""),
            Regex("""supabase\.co""", RegexOption.IGNORE_CASE),
        )

    @Test
    fun `PairedAboutTab draws PrivacySecurityCard beside LicenceCard`() {
        val aboutTab = codeOnly(mainSource("java/com/jeffers/phonediary/screens/PairedAboutTab.kt"))
        assertTrue(
            "PairedAboutTab must draw PrivacySecurityCard()",
            Regex("""\bPrivacySecurityCard\s*\(""").containsMatchIn(aboutTab),
        )
        assertTrue(
            "PairedAboutTab must keep LicenceCard()",
            Regex("""\bLicenceCard\s*\(""").containsMatchIn(aboutTab),
        )
        val paired = codeOnly(pairedHomeSource())
        assertTrue(
            "the paired home must expose PrivacySecurityCard()",
            Regex("""\bPrivacySecurityCard\s*\(""").containsMatchIn(paired),
        )
    }

    @Test
    fun `PrivacySecurityScreen uses local string resources and secure scrollable dialog without WebView`() {
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/screens/PrivacySecurityScreen.kt"))
        for (name in requiredStrings) {
            assertTrue("PrivacySecurityScreen must reference R.string.$name", source.contains("R.string.$name"))
        }
        assertTrue("Dialog must use secureDialogProperties()", source.contains("secureDialogProperties()"))
        assertTrue("Dialog must apply SecureDialogWindow()", source.contains("SecureDialogWindow()"))
        assertTrue("Dialog body must be scrollable", source.contains("verticalScroll("))
        assertFalse("PrivacySecurityScreen must never use WebView", source.contains("WebView"))
        assertFalse("PrivacySecurityScreen must never open network URLs", source.contains("http://") || source.contains("https://"))
    }

    @Test
    fun `both English and Spanish string resources define all offline hub copy without jargon`() {
        val enXml = moduleResFile("app", "values/strings.xml").readText()
        val esXml = moduleResFile("app", "values-es/strings.xml").readText()

        for ((locale, xml) in listOf("en" to enXml, "es" to esXml)) {
            for (name in requiredStrings) {
                assertTrue("$locale strings.xml is missing @string/$name", xml.contains("name=\"$name\""))
            }
            val hubBlock =
                requiredStrings.joinToString("\n") { name ->
                    Regex("""<string name="$name">([\s\S]*?)</string>""")
                        .find(xml)
                        ?.groupValues
                        ?.get(1)
                        .orEmpty()
                }
            for (pattern in bannedJargon) {
                assertFalse(
                    "$locale offline disclosure must not contain $pattern",
                    pattern.containsMatchIn(hubBlock),
                )
            }
        }
    }
}
