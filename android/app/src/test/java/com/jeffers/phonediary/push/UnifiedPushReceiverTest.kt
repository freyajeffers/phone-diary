package com.jeffers.phonediary.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedPushReceiverTest {
    @Test
    fun `valid distributor wake schedules one immediate sync`() {
        var schedules = 0
        val receiver = UnifiedPushReceiver { schedules++ }

        assertTrue(receiver.onMessage("{\"v\":1,\"t\":\"sync\"}".toByteArray()))
        assertFalse(receiver.onMessage("{\"v\":1,\"t\":\"sync\"}".toByteArray()))
        assertEquals(1, schedules)
    }

    @Test
    fun `data-bearing distributor message never reaches the sync scheduler`() {
        var schedules = 0
        val receiver = UnifiedPushReceiver { schedules++ }

        assertFalse(receiver.onMessage("{\"v\":1,\"t\":\"sync\",\"command\":\"reset\"}".toByteArray()))
        assertFalse(receiver.onMessage("not-json".toByteArray()))
        assertEquals(0, schedules)
    }
}
