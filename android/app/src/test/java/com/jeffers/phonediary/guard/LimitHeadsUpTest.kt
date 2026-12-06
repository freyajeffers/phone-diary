package com.jeffers.phonediary.guard

import com.jeffers.phonediary.guard.LimitHeadsUp.Action
import com.jeffers.phonediary.guard.LimitHeadsUp.NoticeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The warning is a promise: one per app per day, five minutes before the app closes, never
 * during a pause and never after the limit has already arrived. These pin the decision that
 * keeps that promise, the mark that remembers it, and the words that carry it — without an
 * Android runtime.
 */
class LimitHeadsUpTest {
    @Test
    fun `the channel and window are the ones the plan names`() {
        assertEquals("pd_limit_heads_up", LimitHeadsUp.CHANNEL_ID)
        assertEquals(300, LimitHeadsUp.THRESHOLD_SECONDS)
    }

    @Test
    fun `inside the last five minutes the notice is posted once`() {
        assertEquals(Action.POST, LimitHeadsUp.decide(300, NoticeState.NONE))
        assertEquals(Action.POST, LimitHeadsUp.decide(240, NoticeState.NONE))
        assertEquals(Action.POST, LimitHeadsUp.decide(1, NoticeState.NONE))
    }

    @Test
    fun `the same app is never warned twice in a day`() {
        assertEquals(Action.NONE, LimitHeadsUp.decide(300, NoticeState.POSTED))
        assertEquals(Action.NONE, LimitHeadsUp.decide(120, NoticeState.POSTED))
        // A grant can lift the budget back above the window and let it fall again; the
        // day's one warning is spent either way.
        assertEquals(Action.NONE, LimitHeadsUp.decide(600, NoticeState.DONE))
        assertEquals(Action.NONE, LimitHeadsUp.decide(60, NoticeState.DONE))
    }

    @Test
    fun `more than five minutes left says nothing`() {
        assertEquals(Action.NONE, LimitHeadsUp.decide(301, NoticeState.NONE))
        assertEquals(Action.NONE, LimitHeadsUp.decide(3600, NoticeState.NONE))
    }

    @Test
    fun `no budget and a spent budget both retire a notice already in the shade`() {
        // A pause, or a rule a parent deleted: there is no countdown left to announce.
        assertEquals(Action.CANCEL, LimitHeadsUp.decide(null, NoticeState.POSTED))
        // The limit has arrived: the block screen is the message now, not a stale warning.
        assertEquals(Action.CANCEL, LimitHeadsUp.decide(0, NoticeState.POSTED))
        assertEquals(Action.CANCEL, LimitHeadsUp.decide(-30, NoticeState.POSTED))
    }

    @Test
    fun `retiring a notice that was never posted is not a notification call`() {
        assertEquals(Action.NONE, LimitHeadsUp.decide(null, NoticeState.NONE))
        assertEquals(Action.NONE, LimitHeadsUp.decide(0, NoticeState.NONE))
        assertEquals(Action.NONE, LimitHeadsUp.decide(3600, NoticeState.DONE))
    }

    @Test
    fun `the mark belongs to one day and one app`() {
        val stored = HeadsUpState.encode("2026-12-06", NoticeState.POSTED)

        assertEquals(NoticeState.POSTED, HeadsUpState.decode(stored, "2026-12-06"))
        // Yesterday's warning is not today's: moving the date forward must not silence it,
        // and moving the date back must not re-arm it.
        assertEquals(NoticeState.NONE, HeadsUpState.decode(stored, "2026-12-07"))
        assertEquals(NoticeState.NONE, HeadsUpState.decode(stored, "2026-12-05"))
        assertEquals(NoticeState.NONE, HeadsUpState.decode(null, "2026-12-06"))
        assertEquals(NoticeState.NONE, HeadsUpState.decode("garbage", "2026-12-06"))
    }

    @Test
    fun `a spent day cannot be re-warned, but the next day can`() {
        val today = HeadsUpState.encode("2026-12-06", NoticeState.POSTED)
        val tomorrow = HeadsUpState.encode("2026-12-07", NoticeState.NONE)

        assertEquals(Action.NONE, LimitHeadsUp.decide(120, HeadsUpState.decode(today, "2026-12-06")))
        assertEquals(Action.POST, LimitHeadsUp.decide(120, HeadsUpState.decode(tomorrow, "2026-12-07")))
    }

    @Test
    fun `minutes are rounded up so the notice never undercounts`() {
        // 61 seconds left is "2 minutes", not "1 minute": the latter is a promise the
        // phone breaks a second later.
        assertEquals("5 minutes left on Maps", LimitHeadsUp.message("Maps", 300).title)
        assertEquals("5 minutes left on Maps", LimitHeadsUp.message("Maps", 299).title)
        assertEquals("4 minutes left on Maps", LimitHeadsUp.message("Maps", 240).title)
        assertEquals("2 minutes left on Maps", LimitHeadsUp.message("Maps", 61).title)
        assertEquals("1 minute left on Maps", LimitHeadsUp.message("Maps", 60).title)
        assertEquals("1 minute left on Maps", LimitHeadsUp.message("Maps", 1).title)
        // Defensive: a caller that has already spent the budget still gets a whole minute.
        assertEquals("1 minute left on Maps", LimitHeadsUp.message("Maps", 0).title)
    }

    @Test
    fun `the notice names the app and the time left`() {
        val message = LimitHeadsUp.message("YouTube", 300)

        assertEquals("5 minutes left on YouTube", message.title)
        assertTrue(message.text, message.text.contains("closes when the time runs out"))
        assertTrue(message.detail, message.detail.contains("YouTube has 5 minutes left today"))
    }

    @Test
    fun `a single remaining minute is not pluralised`() {
        val message = LimitHeadsUp.message("Maps", 20)

        assertEquals("1 minute left on Maps", message.title)
        assertTrue(message.detail, message.detail.contains("Maps has 1 minute left today"))
    }
}
