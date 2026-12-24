package com.jeffers.phonediary.notifications

import com.jeffers.phonediary.allMainSources
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.moduleResFile
import com.jeffers.phonediary.ui.LocaleTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.ZoneId
import java.util.Locale

/**
 * The notification copy's contract, read from `strings.xml` itself.
 *
 * A child reads these sentences when an app closes, when a parent adds time, and when a
 * limit is lifted. The tone is the feature: a notice that sounds like a punishment is a
 * notice a family turns off. Four things are pinned here —
 *
 * 1. no alarm words, no exclamation marks, no capitals;
 * 1. every sentence ends in a full stop, and every label does not;
 * 1. every declared string has a reader, so copy cannot rot into a dead resource;
 * 1. every format string is filled by the builder that uses it.
 */
class NotificationCopyTest {
    private val strings = NotificationCopyFixture.strings
    private val copy = NotificationCopyFixture.copy()

    // The listener's label and description are the notification-access permission card
    // shown by Android, not a notice this app posts; their reader is the manifest.
    private val notificationCopy =
        strings.filterKeys {
            it.startsWith("notification_") && !it.startsWith("notification_listener_")
        }

    @Test
    fun `every notification string is calm and free of alarm words`() {
        assertTrue("strings.xml declares no notification copy", notificationCopy.isNotEmpty())
        val alarmWords =
            listOf(
                "alert",
                "warning",
                "urgent",
                "violation",
                "punish",
                "denied",
                "you must",
                "failed",
                "error",
            )
        for ((name, value) in notificationCopy) {
            assertFalse("$name shouts with an exclamation mark: $value", value.contains("!"))
            assertFalse(
                "$name is written in capitals: $value",
                value.any { it.isLetter() } && value == value.uppercase(Locale.ROOT),
            )
            for (word in alarmWords) {
                assertFalse(
                    "$name uses the alarm word '$word': $value",
                    value.lowercase(Locale.ROOT).contains(word),
                )
            }
        }
    }

    @Test
    fun `a sentence ends with a full stop and a label does not`() {
        val sentences =
            notificationCopy.filterKeys {
                it.endsWith("_text") || it.endsWith("_detail") || it.endsWith("_description")
            }
        for ((name, value) in sentences) {
            assertTrue("$name should end with a full stop: $value", value.endsWith("."))
        }
        val labels = notificationCopy.filterKeys { it.endsWith("_title") || it.endsWith("_channel") }
        for ((name, value) in labels) {
            assertFalse("$name is a label, not a sentence: $value", value.endsWith("."))
        }
    }

    @Test
    fun `every notification string has a reader in the app`() {
        // Kotlin reads resources with R.string.name; the manifest and the res files read
        // them with @string/name. Both count as a reader, or the permission labels the
        // notification listener declares in the manifest would look like dead copy.
        val source =
            allMainSources()
                .plus(
                    listOf("app", "core-ui")
                        .map { module -> moduleResFile(module, "values/strings.xml") }
                        .filter(File::isFile),
                ).filter { it.extension in SOURCE_EXTENSIONS }
                .joinToString("\n") { it.readText() }
        val used =
            Regex("(?:R\\.string\\.|@string/)(\\w+)")
                .findAll(source)
                .map { it.groupValues[1] }
                .toSet()
        val unread = notificationCopy.keys.filterNot { it in used }
        assertTrue("notification copy nothing reads: $unread", unread.isEmpty())
    }

    @Test
    fun `the builders use the words from strings xml`() {
        val bonus = ParentUpdateMessages.bonus("YouTube", 30, copy)
        assertEquals(strings.getValue("notification_bonus_title"), bonus.title)
        assertEquals("30 minutes more on YouTube today.", bonus.text)
        assertEquals("A parent added 30 minutes to YouTube for today. It is already applied.", bonus.detail)

        val resume = ParentUpdateMessages.resume(copy)
        assertEquals(strings.getValue("notification_resume_title"), resume.title)
        assertEquals(strings.getValue("notification_resume_text"), resume.text)
        assertEquals(strings.getValue("notification_resume_detail"), resume.detail)
    }

    @Test
    fun `every placeholder is filled`() {
        val zone = ZoneId.of("America/Los_Angeles")
        val locale = Locale.US
        val pause =
            checkNotNull(
                ParentUpdateMessages.pause(1796598900000L, 1796587200000L, zone, locale, copy),
            )
        val rendered =
            listOf(
                ParentUpdateMessages.bonus("YouTube", 30, copy).let { it.text to it.detail },
                pause.text to pause.detail,
            ).flatMap { (text, detail) -> listOf(text, detail) }

        for (value in rendered) {
            assertFalse("a placeholder survived: $value", value.contains("%"))
        }
        assertTrue(pause.text, pause.text.startsWith("Limits are paused until "))
        assertTrue(pause.detail, pause.detail.endsWith(" They come back on their own."))
    }

    @Test
    fun `the pause notice is one calm sentence pair`() {
        val zone = ZoneId.of("America/Los_Angeles")
        val locale = Locale.US
        val pause =
            checkNotNull(
                ParentUpdateMessages.pause(1796598900000L, 1796587200000L, zone, locale, copy),
            )
        val time = LocaleTime.short(1796598900000L, zone, locale)
        assertEquals("Limits are paused until $time. Emergency calls still work.", pause.text)
        assertEquals(
            "A parent paused time limits until $time. They come back on their own.",
            pause.detail,
        )
        // The guard's own paused notice reads from the same catalog; pin its wording too,
        // so a later copy edit has to be deliberate.
        assertEquals(
            "Nothing is being blocked. Turn on Phone Diary under Accessibility, then come back. " +
                "This notice goes away when it is on.",
            strings.getValue("notification_limits_paused_detail"),
        )
    }

    @Test
    fun `the builders carry no sentences of their own`() {
        val messages =
            mainSource("java/com/jeffers/phonediary/notifications/ParentUpdateMessages.kt")
        assertFalse(
            "a title/text/detail literal is copy that escaped strings.xml",
            Regex("(?:title|text|detail)\\s*=\\s*\"").containsMatchIn(messages),
        )

        val watchdog = mainSource("java/com/jeffers/phonediary/limits/LimitsWatchdog.kt")
        assertFalse(
            "the watchdog still spells its notice instead of reading it",
            Regex("(?:setContentTitle|setContentText|bigText)\\(\\s*\"").containsMatchIn(watchdog),
        )
        assertTrue(
            "the watchdog should read its notice from strings.xml",
            watchdog.contains("R.string.notification_limits_paused_title"),
        )
    }

    private companion object {
        val SOURCE_EXTENSIONS = setOf("kt", "xml", "java")
    }
}
