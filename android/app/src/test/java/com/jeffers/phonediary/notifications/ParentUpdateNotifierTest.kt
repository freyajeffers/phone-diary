package com.jeffers.phonediary.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.util.Locale

/**
 * The notice text is the whole product here: a wrong minute count or an ambiguous
 * clock time is a promise the phone then breaks. These read the same strings the
 * child reads, without an Android runtime.
 */
class ParentUpdateNotifierTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val locale = Locale.US
    private val copy = NotificationCopyFixture.copy()

    /** 2026-12-06 12:00 in Pacific — the local date both deadlines are judged against. */
    private val noon = 1796587200000L

    /** 2026-12-06 15:15 in Pacific. */
    private val thisAfternoon = 1796598900000L

    @Test
    fun `the channel is the one the plan names`() {
        assertEquals("pd_parent_updates", ParentUpdateNotifier.CHANNEL_ID)
    }

    @Test
    fun `a grant names the app and the minutes`() {
        val message = ParentUpdateMessages.bonus("YouTube", 30, copy)

        assertEquals(ParentUpdateNotifier.NOTIFICATION_ID_BONUS, message.notificationId)
        assertEquals("Extra time added", message.title)
        assertTrue(message.text, message.text.contains("30 minutes"))
        assertTrue(message.text, message.text.contains("YouTube"))
        assertTrue(message.text, message.text.contains("today"))
        assertTrue(message.detail, message.detail.contains("30 minutes"))
    }

    @Test
    fun `a single granted minute is not pluralised`() {
        assertEquals("1 minute", copy.minutes(1))
        assertEquals("30 minutes", copy.minutes(30))
        assertTrue(ParentUpdateMessages.bonus("Maps", 1, copy).text.contains("1 minute"))
    }

    /**
     * The same sentences in Spanish, through the same builder: the copy object is the only
     * thing that changes, which is the point of resolving it from resources.
     */
    @Test
    fun `a translated catalog changes the sentence and nothing else`() {
        val spanish = copy.copy(minutes = { count -> if (count == 1) "$count minuto" else "$count minutos" })

        assertTrue(ParentUpdateMessages.bonus("Maps", 30, spanish).text.contains("30 minutos"))
        assertTrue(ParentUpdateMessages.bonus("Maps", 1, spanish).text.contains("1 minuto"))
    }

    @Test
    fun `a pause on the same day names the clock time and reassures about emergencies`() {
        val message = checkNotNull(ParentUpdateMessages.pause(thisAfternoon, noon, zone, locale, copy))

        assertEquals(ParentUpdateNotifier.NOTIFICATION_ID_PAUSE, message.notificationId)
        assertEquals("Screen time is paused", message.title)
        assertTrue(message.text, message.text.contains("3:15"))
        assertTrue(message.text, message.text.contains("PM"))
        assertTrue(message.text, message.text.contains("Emergency calls still work"))
    }

    @Test
    fun `a pause past midnight says tomorrow instead of a bare clock time`() {
        val message = checkNotNull(ParentUpdateMessages.pause(thisAfternoon + ONE_DAY, noon, zone, locale, copy))

        assertTrue(message.text, message.text.contains("tomorrow at"))
        assertTrue(message.text, message.text.contains("3:15"))
    }

    @Test
    fun `a pause further out carries the date too`() {
        val message = checkNotNull(ParentUpdateMessages.pause(thisAfternoon + 2 * ONE_DAY, noon, zone, locale, copy))

        assertTrue(message.text, message.text.contains("Dec 8, 2026 at"))
    }

    @Test
    fun `a pause that already lapsed announces nothing`() {
        assertNull(ParentUpdateMessages.pause(noon - 1, noon, zone, locale, copy))
        assertNull(ParentUpdateMessages.pause(noon, noon, zone, locale, copy))
    }

    @Test
    fun `resume has its own id so it does not overwrite the pause notice`() {
        val pause = checkNotNull(ParentUpdateMessages.pause(thisAfternoon, noon, zone, locale, copy))
        val resume = ParentUpdateMessages.resume(copy)

        assertEquals(ParentUpdateNotifier.NOTIFICATION_ID_RESUME, resume.notificationId)
        assertTrue(pause.notificationId != resume.notificationId)
        assertEquals("Screen time is back on", resume.title)
        assertTrue(resume.text, resume.text.contains("Limits apply again"))
    }

    private companion object {
        const val ONE_DAY = 24L * 60 * 60 * 1000
    }
}
