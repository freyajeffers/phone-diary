package com.jeffers.phonediary.notifications

import com.jeffers.phonediary.moduleResFile
import java.io.File
import java.util.Locale

/**
 * The real `strings.xml`, read as a map.
 *
 * Gradle runs unit tests with the module directory as the working directory, and an IDE
 * may run them from the repo root; both resolve to the same file here. A JVM test has no
 * Android runtime to resolve resources from, and reading the file is the point: the copy
 * the child reads is the copy these tests assert.
 *
 * Plurals are read from the same file rather than duplicated in Kotlin. Android's
 * `getQuantityString` selects a form from CLDR data the JVM test does not have, so the
 * fixture applies the one rule English needs (one, other) to the catalog's own items —
 * which still means the *words* asserted are the words shipped, not a copy of them.
 */
internal object NotificationCopyFixture {
    val strings: Map<String, String> = parse()
    val plurals: Map<String, Map<String, String>> = parsePlurals()

    fun copy(): ParentUpdateCopy =
        ParentUpdateCopy(
            bonusTitle = strings.getValue("notification_bonus_title"),
            bonusText = strings.getValue("notification_bonus_text"),
            bonusDetail = strings.getValue("notification_bonus_detail"),
            pauseTitle = strings.getValue("notification_pause_title"),
            pauseText = strings.getValue("notification_pause_text"),
            pauseDetail = strings.getValue("notification_pause_detail"),
            resumeTitle = strings.getValue("notification_resume_title"),
            resumeText = strings.getValue("notification_resume_text"),
            resumeDetail = strings.getValue("notification_resume_detail"),
            deadlineTomorrow = strings.getValue("notification_deadline_tomorrow"),
            deadlineDated = strings.getValue("notification_deadline_dated"),
            minutes = ::minutes,
        )

    /** The English plural rule over the catalog's own `notification_minutes` items. */
    fun minutes(count: Int): String {
        val forms = plurals.getValue("notification_minutes")
        val form = forms["one"].takeIf { count == 1 } ?: forms.getValue("other")
        return String.format(Locale.ROOT, form, count)
    }

    private fun parse(): Map<String, String> {
        val candidates =
            listOf(
                moduleResFile("core-ui", "values/strings.xml"),
                moduleResFile("app", "values/strings.xml"),
            )
        val file = candidates.firstOrNull { it.isFile }
        requireNotNull(file) { "strings.xml not found from ${File("").absoluteFile}" }
        // `[^>]*` after the name absorbs attributes such as `translatable="false"`.
        val pattern = Regex("<string\\s+name=\"([^\"]+)\"[^>]*>(.*?)</string>", RegexOption.DOT_MATCHES_ALL)
        return pattern
            .findAll(file.readText())
            .associate { match -> match.groupValues[1] to unescape(match.groupValues[2]) }
    }

    /** `plurals` name -> quantity -> sentence, from `<plurals>` blocks in the same file. */
    private fun parsePlurals(): Map<String, Map<String, String>> {
        val file = moduleResFile("core-ui", "values/strings.xml")
        require(file.isFile) { "strings.xml not found from ${File("").absoluteFile}" }
        val block = Regex("<plurals\\s+name=\"([^\"]+)\"[^>]*>(.*?)</plurals>", RegexOption.DOT_MATCHES_ALL)
        val item = Regex("<item\\s+quantity=\"([^\"]+)\"[^>]*>(.*?)</item>", RegexOption.DOT_MATCHES_ALL)
        return block
            .findAll(file.readText())
            .associate { match ->
                match.groupValues[1] to
                    item
                        .findAll(match.groupValues[2])
                        .associate { entry -> entry.groupValues[1] to unescape(entry.groupValues[2]) }
            }
    }

    private fun unescape(value: String): String =
        value
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("\\'", "'")
            .trim()
}
