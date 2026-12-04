package com.jeffers.phonediary.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PushWakeHandlerTest {
    @Test
    fun `valid wakes schedule one sync within the coalescing window`() {
        var now = 1_000L
        var schedules = 0
        val handler = PushWakeHandler(clock = { now }) { schedules++ }

        assertTrue(handler.accept("{\"v\":1,\"t\":\"sync\"}".toByteArray()))
        assertFalse(handler.accept("{\"v\":1,\"t\":\"sync\"}".toByteArray()))
        assertEquals(1, schedules)

        now += PushWakeHandler.COALESCE_MILLIS + 1
        assertTrue(handler.accept("{\"v\":1,\"t\":\"sync\"}".toByteArray()))
        assertEquals(2, schedules)
    }

    @Test
    fun `invalid wakes never schedule a sync`() {
        var schedules = 0
        val handler = PushWakeHandler(clock = { 1_000L }) { schedules++ }

        assertFalse(handler.accept("{\"v\":1,\"t\":\"sync\",\"command\":\"reset\"}".toByteArray()))
        assertFalse(handler.accept("not-json".toByteArray()))
        assertEquals(0, schedules)
    }
}
