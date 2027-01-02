package com.jeffers.phonediary.screens

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.pairedHomeSource
import com.jeffers.phonediary.stringResources
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Verifies the offline Privacy & Security notice bundled in res/raw/ and rendered on the About tab.
 */
class TrustNoticeTest {
    private val englishNotice: String by lazy { File("src/main/res/raw/trust_notice.txt").readText() }
    private val spanishNotice: String by lazy { File("src/main/res/raw-es/trust_notice.txt").readText() }

    @Test
    fun `localized raw trust notices are packaged and avoid technical jargon`() {
        assertTrue("res/raw/trust_notice.txt is blank", englishNotice.isNotBlank())
        assertTrue("res/raw-es/trust_notice.txt is blank", spanishNotice.isNotBlank())
        assertTrue("English notice should cover privacy", englishNotice.contains("PRIVACY NOTICE"))
        assertTrue("English notice should cover honest limits", englishNotice.contains("SECURITY AND HONEST LIMITS"))
        assertTrue("Spanish notice should cover privacy", spanishNotice.contains("AVISO DE PRIVACIDAD"))
        assertTrue("Spanish notice should cover honest limits", spanishNotice.contains("SEGURIDAD Y LÍMITES HONESTOS"))

        val forbiddenJargon = listOf("ADV-7", "ADV-8", "ADV-9", "ECDSA P-256", "WITNESS_ABSENT", "RELEASE_UNREPORTED", "WORM")
        for (term in forbiddenJargon) {
            assertFalse("English raw notice leaks jargon $term", englishNotice.contains(term))
            assertFalse("Spanish raw notice leaks jargon $term", spanishNotice.contains(term))
        }
    }

    @Test
    fun `TrustNoticeScreen reads R_raw_trust_notice off the main thread`() {
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/screens/TrustNoticeScreen.kt"))
        assertTrue(
            "TrustNoticeScreen must read R.raw.trust_notice",
            Regex("""openRawResource\(\s*R\.raw\.trust_notice\s*\)""").containsMatchIn(source),
        )
        assertTrue(
            "TrustNoticeScreen must read raw resource off the main thread",
            source.contains("Dispatchers.IO"),
        )
    }

    @Test
    fun `the child home About tab renders TrustNoticeCard beside LicenceCard`() {
        val paired = codeOnly(pairedHomeSource())
        assertTrue(
            "the paired home does not draw TrustNoticeCard()",
            Regex("""\bTrustNoticeCard\s*\(""").containsMatchIn(paired),
        )
        assertTrue(
            "the paired home does not draw LicenceCard()",
            Regex("""\bLicenceCard\s*\(""").containsMatchIn(paired),
        )
    }

    @Test
    fun `the card and dialog use string resources rather than hardcoded copy`() {
        val strings = stringResources()
        val requiredKeys =
            listOf(
                "trust_notice_title",
                "trust_notice_sentence",
                "trust_notice_open",
                "trust_notice_dialog_title",
                "trust_notice_close",
                "trust_notice_unavailable",
            )
        for (name in requiredKeys) {
            assertTrue("strings.xml is missing @string/$name", strings.contains("name=\"$name\""))
        }
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/screens/TrustNoticeScreen.kt"))
        for (name in requiredKeys) {
            assertTrue("TrustNoticeScreen should reference R.string.$name", source.contains("R.string.$name"))
        }
    }
}
