package com.jeffers.phonediary.guard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.util.Locale

/**
 * The block screen is quoted back to a parent, so its sentences are the product. These
 * read exactly what the child reads — the pause end time included — without a device.
 */
class BlockUiStateTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val locale = Locale.US

    /** 2026-12-06 15:15 in Pacific. */
    private val pauseEndsAtMillis = 1796598900000L

    private fun state(
        request: BlockRequest,
        canAsk: Boolean = true,
        askState: String? = null,
    ) = blockUiState(
        request = request,
        appLabel = "YouTube",
        canAsk = canAsk,
        askState = askState,
        zone = zone,
        locale = locale,
    )

    @Test
    fun `the title names the app`() {
        assertEquals("Time's up for YouTube", state(BlockRequest(packageName = "x")).title)
    }

    @Test
    fun `a spent limit names the limit and the usage`() {
        val ui = state(BlockRequest(budgetSeconds = 3600, usedSeconds = 3600))

        assertEquals(
            "The limit for today was 60 minutes, and you have used 60 minutes.",
            ui.summary,
        )
        assertEquals(
            "A parent can change this in the family portal. Emergency calls always work.",
            ui.footnote,
        )
    }

    @Test
    fun `a grant says where the extra minutes came from`() {
        // A one-minute limit plus a fifteen-minute grant: the screen must not read "16
        // minutes" with no explanation of the fifteen.
        val ui = state(BlockRequest(budgetSeconds = 960, usedSeconds = 960, grantedSeconds = 900))

        assertEquals(
            "The limit for today was 16 minutes, including 15 minutes a parent added, " +
                "and you have used 16 minutes.",
            ui.summary,
        )
    }

    @Test
    fun `a partial minute of usage reads as one, not zero`() {
        val ui = state(BlockRequest(budgetSeconds = 3600, usedSeconds = 30))

        assertTrue(ui.summary, ui.summary.contains("you have used 1 minute"))
        assertFalse(ui.summary, ui.summary.contains("you have used 0 minutes"))
    }

    @Test
    fun `an app with no budget says so instead of quoting zero minutes`() {
        assertEquals("This app is not available today.", state(BlockRequest()).summary)
    }

    @Test
    fun `a pause names the local hour it ends`() {
        val ui =
            state(
                BlockRequest(
                    packageName = "x",
                    paused = true,
                    pausedUntilMillis = pauseEndsAtMillis,
                ),
                canAsk = false,
            )

        assertEquals("A parent has paused this app until 3:15 PM.", ui.summary)
        assertEquals(
            "It comes back on its own at 3:15 PM. Emergency calls always work.",
            ui.footnote,
        )
        assertFalse(ui.canAsk)
    }

    @Test
    fun `a pause without a carried deadline keeps the vaguer sentence`() {
        val ui = state(BlockRequest(paused = true), canAsk = false)

        assertEquals("A parent has paused this app for now.", ui.summary)
        assertEquals(
            "It will come back when they unpause it. Emergency calls always work.",
            ui.footnote,
        )
    }

    @Test
    fun `the ask state and the ask offer pass through`() {
        val asking = state(BlockRequest(budgetSeconds = 60, usedSeconds = 60), askState = "Asking…")

        assertTrue(asking.canAsk)
        assertEquals("Asking…", asking.askState)
        assertEquals(null, state(BlockRequest()).askState)
    }
}
