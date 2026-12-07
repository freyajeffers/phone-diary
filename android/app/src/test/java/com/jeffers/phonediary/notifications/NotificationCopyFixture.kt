package com.jeffers.phonediary.notifications

import com.jeffers.phonediary.moduleResFile
import java.io.File

/**
 * The real `strings.xml`, read as a map.
 *
 * Gradle runs unit tests with the module directory as the working directory, and an IDE
 * may run them from the repo root; both resolve to the same file here. A JVM test has no
 * Android runtime to resolve resources from, and reading the file is the point: the copy
 * the child reads is the copy these tests assert.
 */
internal object NotificationCopyFixture {
    val strings: Map<String, String> = parse()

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
        )

    private fun parse(): Map<String, String> {
        val candidates =
            listOf(
                moduleResFile("core-ui", "values/strings.xml"),
                moduleResFile("app", "values/strings.xml"),
            )
        val file = candidates.firstOrNull { it.isFile }
        requireNotNull(file) { "strings.xml not found from ${File("").absoluteFile}" }
        val pattern = Regex("<string name=\"([^\"]+)\">(.*?)</string>", RegexOption.DOT_MATCHES_ALL)
        return pattern
            .findAll(file.readText())
            .associate { match -> match.groupValues[1] to unescape(match.groupValues[2]) }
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
