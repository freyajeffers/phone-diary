package com.jeffers.phonediary.data

import com.jeffers.phonediary.sync.CommandApplier
import com.jeffers.phonediary.sync.resetDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandApplierResetTest {
    @Test
    fun `reset acknowledges applied only after every local cleanup step succeeds`() {
        val events = mutableListOf<String>()
        val acknowledgements = mutableListOf<Triple<String, String, String?>>()

        val result =
            resetDevice(
                commandId = "reset-1",
                acknowledge = { id, status, reason ->
                    acknowledgements += Triple(id, status, reason)
                    events += "ack:$status"
                },
                wipeLocalState = { events += "wipe" },
                clearDeviceStore = { events += "clear" },
                cancelSync = { events += "cancel" },
            )

        assertTrue(result)
        assertEquals(listOf("wipe", "clear", "cancel", "ack:applied"), events)
        assertEquals(listOf(Triple("reset-1", "applied", null)), acknowledgements)
    }

    @Test
    fun `a day override re-runs the native governance state`() {
        assertTrue(CommandApplier.requiresGovernanceReconcile("day_override"))
        assertFalse(CommandApplier.requiresGovernanceReconcile("policy_refresh"))
    }

    @Test
    fun `reset rejects and stops when local cleanup fails`() {
        val events = mutableListOf<String>()
        val acknowledgements = mutableListOf<Triple<String, String, String?>>()

        val result =
            resetDevice(
                commandId = "reset-2",
                acknowledge = { id, status, reason ->
                    acknowledgements += Triple(id, status, reason)
                    events += "ack:$status"
                },
                wipeLocalState = { events += "wipe" },
                clearDeviceStore = {
                    events += "clear"
                    error("store unavailable")
                },
                cancelSync = { events += "cancel" },
            )

        assertFalse(result)
        assertEquals(listOf("wipe", "clear", "ack:rejected"), events)
        assertEquals(listOf(Triple("reset-2", "rejected", "reset_failed")), acknowledgements)
    }
}
