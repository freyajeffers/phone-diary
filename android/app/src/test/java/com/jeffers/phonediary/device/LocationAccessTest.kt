package com.jeffers.phonediary.device

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The three location answers the phone reports, kept apart on purpose.
 *
 * The app used to answer one question — "is the permission granted?" — and reported
 * `granted` for a phone whose Location switch was off and whose sync worker could not
 * read a position at all. That is the same silence the capability report exists to end:
 * a parent turns location on, nothing arrives, and every screen says the permission is
 * fine. These cases pin which state each phone is actually in, because the portal sends
 * the parent to a different setting for each one.
 */
class LocationAccessTest {
    private val allOff =
        LocationAccess(
            permitted = false,
            precise = false,
            masterSwitchOn = true,
            backgroundGranted = false,
        )

    @Test
    fun `no permission is denied even when the switch is on`() {
        assertEquals(LocationAccess.DENIED, allOff.locationState)
        assertEquals(LocationAccess.DENIED, allOff.preciseState)
    }

    @Test
    fun `a granted permission with the switch off is unavailable, not denied`() {
        val switchedOff = allOff.copy(permitted = true, precise = true, masterSwitchOn = false)

        // `denied` would send the parent to the app's permission page, which already says
        // allowed; the switch is in the phone's own settings.
        assertEquals(LocationAccess.UNAVAILABLE, switchedOff.locationState)
        assertEquals(LocationAccess.UNAVAILABLE, switchedOff.preciseState)
    }

    @Test
    fun `coarse-only is a usable location grant but not a precise one`() {
        val coarse = allOff.copy(permitted = true, precise = false)

        assertEquals(LocationAccess.GRANTED, coarse.locationState)
        assertEquals(LocationAccess.DENIED, coarse.preciseState)
    }

    @Test
    fun `background permission is reported on its own and never downgrades location`() {
        val foregroundOnly = allOff.copy(permitted = true, precise = true, backgroundGranted = false)
        val allDay = foregroundOnly.copy(backgroundGranted = true)

        // `location` must stay `granted`: the consent gate treats anything else as "this
        // category may not be enabled", and a foreground grant is a real grant. The
        // limitation travels in its own capability so it can be explained without being
        // able to switch collection off.
        assertEquals(LocationAccess.GRANTED, foregroundOnly.locationState)
        assertEquals(LocationAccess.DENIED, foregroundOnly.backgroundState)
        assertEquals(LocationAccess.GRANTED, allDay.backgroundState)
    }

    @Test
    fun `the reported states are the vocabulary the server accepts`() {
        val states =
            setOf(
                allOff.locationState,
                allOff.preciseState,
                allOff.backgroundState,
                allOff.copy(permitted = true).locationState,
                allOff.copy(permitted = true, masterSwitchOn = false).locationState,
            )

        // rpc_report_capabilities_v1 refuses an unknown state with PT400, and a refused
        // row fails the entire report — the same hazard as an unknown name.
        assertEquals(setOf("granted", "denied", "unavailable"), states)
    }
}
