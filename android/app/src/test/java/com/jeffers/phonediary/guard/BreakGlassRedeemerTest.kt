package com.jeffers.phonediary.guard

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.security.BreakGlass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R12-A8-07: what an offline code may actually do.
 *
 * Two scopes were wrong. `dns_pause_15m` was wired to the *pause store*, so a parent's code
 * that promised fifteen minutes of open internet blocked the child in more apps — from the
 * one screen she was already blocked on, where it changed nothing she could see. And
 * `unenroll`, which the server mints for an owner, fell into `else -> false` and was
 * answered with the wrong-code sentence, so an owner holding a real code was told she had
 * mistyped it.
 */
class BreakGlassRedeemerTest {
    private val actions = RecordingActions()
    private val recorded = mutableListOf<String>()
    private val redeemer = BreakGlassRedeemer(actions) { scope, detail -> recorded += "$scope:$detail" }

    @Test
    fun `dns_pause_15m opens Private DNS and does not pause apps`() {
        assertEquals(BreakGlassOutcome.APPLIED, redeemer.apply("dns_pause_15m", "com.android.chrome"))
        assertEquals(listOf("dns:15"), actions.done)
        assertTrue(
            "a pause that blocks more apps is not what the name promises",
            actions.done.none { it.startsWith("pause") },
        )
    }

    @Test
    fun `dns_pause_15m reports an unavailable phone rather than claiming success`() {
        val closed = RecordingActions(dnsOpens = false)
        val outcome = BreakGlassRedeemer(closed).apply("dns_pause_15m", "")
        assertEquals(BreakGlassOutcome.UNAVAILABLE, outcome)
    }

    @Test
    fun `unenroll is named, refused, and pointed at the portal`() {
        assertEquals(BreakGlassOutcome.PORTAL_ONLY, redeemer.apply(BreakGlass.UNENROLL_SCOPE, ""))
        assertTrue("no action may run for an owner scope", actions.done.isEmpty())
        assertTrue(recorded.any { it.startsWith("unenroll:refused") })
    }

    @Test
    fun `an unknown scope is unavailable, not silently fine`() {
        assertEquals(BreakGlassOutcome.UNAVAILABLE, redeemer.apply("factory_reset", ""))
        assertTrue(actions.done.isEmpty())
    }

    @Test
    fun `every applied redemption leaves a receipt`() {
        redeemer.apply("bonus_30m", "com.android.chrome")
        redeemer.apply("dns_pause_15m", "")
        redeemer.apply("exit_focus", "com.android.chrome")
        assertEquals(3, recorded.size)
        assertTrue(recorded.all { it.isNotBlank() })
    }

    @Test
    fun `the verification set recognizes the owner scope without performing it`() {
        // Recognising it is what lets the sentence be truthful; performing it is what the
        // block screen must never do.
        assertTrue(BreakGlass.ATTEMPTED_SCOPES.contains(BreakGlass.UNENROLL_SCOPE))
        assertFalse(BreakGlass.DEVICE_SCOPES.contains(BreakGlass.UNENROLL_SCOPE))
        val entry = codeOnly(mainSource("java/com/jeffers/phonediary/guard/BreakGlassEntry.kt"))
        assertTrue(entry.contains("scopes = BreakGlass.ATTEMPTED_SCOPES"))
        assertTrue(
            "the screen maps the refusal to the sentence that says where the code belongs",
            entry.contains("BreakGlassOutcome.PORTAL_ONLY ->"),
        )
    }

    @Test
    fun `the device path records into the capture log`() {
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/guard/BreakGlassRedeemer.kt"))
        assertTrue(source.contains("BREAKGLASS_REDEEMED"))
        assertTrue("the dns write is installed, not imported", source.contains("DnsPause.pauseFor("))
        val app = codeOnly(mainSource("java/com/jeffers/phonediary/PhoneDiaryApplication.kt"))
        assertTrue(
            "and it is installed at process start, or the scope can never work",
            app.contains("DnsPause.install("),
        )
        assertTrue(app.contains("PrivateDnsManager.pauseForBreakGlass("))
    }

    private class RecordingActions(
        private val dnsOpens: Boolean = true,
    ) : BreakGlassActions {
        val done = mutableListOf<String>()

        override fun pausePrivateDns(minutes: Int): Boolean {
            done += "dns:$minutes"
            return dnsOpens
        }

        override fun addBonus(
            packageName: String,
            minutes: Int,
        ) {
            done += "bonus:$packageName"
        }

        override fun release(packageName: String) {
            done += "release:$packageName"
        }
    }
}
