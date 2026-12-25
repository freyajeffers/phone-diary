package com.jeffers.phonediary.screens

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.pairedHomeSource
import com.jeffers.phonediary.stringResources
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The licence obligation, checked where it can actually be checked.
 *
 * The audit (`tools/licensing/license-audit.mjs`) proves the repository's `NOTICE` is
 * complete and that the copy in `assets/` matches it byte for byte. This test is the other
 * half: that the app *draws* it, from a place a user reaches, with copy that says what it
 * is. SQLCipher's Community Edition licence asks for the notice in a user-accessible
 * location, and "the file exists in the APK" is not one — a string in an asset nobody
 * renders is as unreachable as the repository copy.
 */
class LicenceAttributionTest {
    private val notice: String by lazy { File("src/main/assets/NOTICE.txt").readText() }

    @Test
    fun `the shipped notice carries every attribution the dependencies require`() {
        // One assertion per licence that obliges attribution, so a failure names the
        // component whose notice went missing rather than "the file changed".
        val required =
            mapOf(
                "the project's own licence" to "GPL-3.0-or-later",
                "AndroidX and Compose" to "The Android Open Source Project",
                "Kotlin" to "JetBrains s.r.o.",
                "UnifiedPush" to "UnifiedPush contributors",
                "Bouncy Castle" to "The Legion of the Bouncy Castle Inc.",
                "SQLCipher" to "ZETETIC, LLC",
                "SQLite" to "sqlite.org",
            )
        for ((component, phrase) in required) {
            assertTrue("NOTICE does not name $component ($phrase)", notice.contains(phrase))
        }
    }

    @Test
    fun `the notice reaches the phone as an asset and the screen reads that asset`() {
        assertTrue("NOTICE.txt is not packaged in the app's assets", notice.isNotBlank())
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/screens/LicenceScreen.kt"))
        assertTrue(
            "LicenceScreen does not read $LICENCE_NOTICE_ASSET from assets",
            // Whitespace-tolerant: ktlint breaks a method chain onto its own lines, and a
            // guard that insists on one exact formatting fails the first time someone runs
            // the formatter.
            Regex("""assets\s*\.\s*open\(\s*LICENCE_NOTICE_ASSET\s*\)""").containsMatchIn(source),
        )
        assertTrue(
            "LICENCE_NOTICE_ASSET must name the file the audit compares",
            source.contains("LICENCE_NOTICE_ASSET = \"NOTICE.txt\""),
        )
    }

    @Test
    fun `the child's home screen offers the licences`() {
        // About is one page of the tabbed home; the attribution is offered on the home
        // wherever the card is drawn, so the whole split is read.
        val paired = codeOnly(pairedHomeSource())
        assertTrue(
            "the paired home does not draw LicenceCard(), so the attribution is packaged and unreachable",
            Regex("""\bLicenceCard\s*\(""").containsMatchIn(paired),
        )
    }

    @Test
    fun `the card and the dialog carry copy rather than hardcoded sentences`() {
        val strings = stringResources()
        val copy =
            listOf(
                "licence_title",
                "licence_sentence",
                "licence_open",
                "licence_dialog_title",
                "licence_close",
                "licence_unavailable",
                "licence_tab_notice",
                "licence_tab_apache",
            )
        for (name in copy) {
            assertTrue("strings.xml is missing @string/$name", strings.contains("name=\"$name\""))
        }
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/screens/LicenceScreen.kt"))
        for (name in listOf("licence_title", "licence_open", "licence_close")) {
            assertTrue("LicenceScreen hardcodes copy instead of R.string.$name", source.contains("R.string.$name"))
        }
    }

    @Test
    fun `the Apache-2_0 licence text reaches the phone as an asset and the screen reads it`() {
        val apache = File("src/main/assets/Apache-2.0.txt").readText()
        assertTrue(
            "Apache-2.0.txt is not packaged in the app's assets",
            apache.contains("Version 2.0, January 2004"),
        )
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/screens/LicenceScreen.kt"))
        assertTrue(
            "LicenceScreen does not read $APACHE_LICENCE_ASSET from assets",
            Regex("""assets\s*\.\s*open\(\s*APACHE_LICENCE_ASSET\s*\)""").containsMatchIn(source),
        )
        assertTrue(
            "APACHE_LICENCE_ASSET must name the file the audit compares",
            source.contains("APACHE_LICENCE_ASSET = \"Apache-2.0.txt\""),
        )
    }
}
