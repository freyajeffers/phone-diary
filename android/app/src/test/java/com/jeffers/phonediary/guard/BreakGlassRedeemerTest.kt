package com.jeffers.phonediary.guard

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.mainSource
import com.jeffers.phonediary.security.BreakGlass
import com.jeffers.phonediary.security.BreakGlassState
import com.jeffers.phonediary.security.BreakGlassVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R12-A8-07: what an offline code may actually do, and what it must never do without one.
 *
 * Two scopes were wrong. `dns_pause_15m` was wired to the *pause store*, so a parent's code
 * that promised fifteen minutes of open internet blocked the child in more apps — from the
 * one screen she was already blocked on, where it changed nothing she could see. And
 * `unenroll`, which the server mints for an owner, fell into `else -> false` and was
 * answered with the wrong-code sentence, so an owner holding a real code was told she had
 * mistyped it.
 *
 * The third claim is the gate: a scope name is not a credential. Every effect here is
 * reached through [BreakGlassRedeemer.apply], which asks a verifier for the typed digits and
 * refuses anything that is not an accepted verdict *for that scope*. The window itself is
 * tested in `DnsPauseWindowTest`.
 */
class BreakGlassRedeemerTest {
    private val actions = RecordingActions()
    private val recorded = mutableListOf<String>()

    private fun redeemer(
        accepts: Set<String> = setOf("bonus_30m", "dns_pause_15m", "exit_focus", BreakGlass.UNENROLL_SCOPE),
        acts: BreakGlassActions = actions,
    ) = BreakGlassRedeemer(
        actions = acts,
        record = { scope, detail -> recorded += "$scope:$detail" },
        verify = { typed ->
            val scope = accepts.firstOrNull { "code-$it" == typed }
            if (scope == null) {
                BreakGlassVerdict.WrongCode(BreakGlassState())
            } else {
                BreakGlassVerdict.Accepted(scope, step = 1L, state = BreakGlassState())
            }
        },
    )

    @Test
    fun `dns_pause_15m opens Private DNS and does not pause apps`() {
        assertEquals(
            BreakGlassOutcome.APPLIED,
            redeemer().apply("code-dns_pause_15m", "dns_pause_15m", "com.android.chrome"),
        )
        assertEquals(listOf("dns:15"), actions.done)
        assertTrue(
            "a pause that blocks more apps is not what the name promises",
            actions.done.none { it.startsWith("pause") },
        )
    }

    @Test
    fun `dns_pause_15m reports an unavailable phone rather than claiming success`() {
        val closed = RecordingActions(dnsOpens = false)
        val outcome = redeemer(acts = closed).apply("code-dns_pause_15m", "dns_pause_15m", "")
        assertEquals(BreakGlassOutcome.UNAVAILABLE, outcome)
    }

    @Test
    fun `unenroll is named, refused, and pointed at the portal`() {
        assertEquals(
            BreakGlassOutcome.PORTAL_ONLY,
            redeemer().apply("code-unenroll", BreakGlass.UNENROLL_SCOPE, ""),
        )
        assertTrue("no action may run for an owner scope", actions.done.isEmpty())
        assertTrue(recorded.any { it.startsWith("unenroll:refused") })
    }

    @Test
    fun `an unknown scope is unavailable, not silently fine`() {
        assertEquals(
            BreakGlassOutcome.UNAVAILABLE,
            redeemer(accepts = setOf("factory_reset")).apply("code-factory_reset", "factory_reset", ""),
        )
        assertTrue(actions.done.isEmpty())
    }

    @Test
    fun `a scope cannot be applied without an accepted code for it`() {
        // No verifier at all is the default: a caller that forgets one gets nothing.
        val bare = BreakGlassRedeemer(actions, record = { scope, detail -> recorded += "$scope:$detail" })
        assertEquals(BreakGlassOutcome.UNAVAILABLE, bare.apply("00000000", "bonus_30m", "com.android.chrome"))
        // A wrong code, and a code that is real but for another scope, are both refused.
        assertEquals(BreakGlassOutcome.UNAVAILABLE, redeemer().apply("11111111", "bonus_30m", "com.android.chrome"))
        assertEquals(
            BreakGlassOutcome.UNAVAILABLE,
            redeemer().apply("code-dns_pause_15m", "bonus_30m", "com.android.chrome"),
        )
        assertEquals(
            BreakGlassOutcome.UNAVAILABLE,
            redeemer(accepts = emptySet()).apply("code-bonus_30m", "bonus_30m", "com.android.chrome"),
        )
        assertTrue("nothing may reach an action without its own accepted code", actions.done.isEmpty())
        assertTrue("and every refusal is on the record", recorded.count { it.contains("refused") } == 4)
    }

    @Test
    fun `a replayed code is refused, because replay is not an accepted verdict`() {
        val replaying =
            BreakGlassRedeemer(
                actions = actions,
                verify = { BreakGlassVerdict.Replayed("bonus_30m", BreakGlassState()) },
            )
        assertEquals(
            BreakGlassOutcome.UNAVAILABLE,
            replaying.apply("code-bonus_30m", "bonus_30m", "com.android.chrome"),
        )
        assertTrue(actions.done.isEmpty())
    }

    @Test
    fun `an action that throws is reported and recorded, not swallowed as success`() {
        val throwing =
            object : BreakGlassActions {
                override fun pausePrivateDns(minutes: Int): Boolean = throw IllegalStateException("no owner")

                override fun addBonus(
                    packageName: String,
                    minutes: Int,
                ) = throw IllegalStateException("no store")

                override fun release(packageName: String) = Unit
            }
        assertEquals(
            BreakGlassOutcome.UNAVAILABLE,
            redeemer(acts = throwing).apply("code-bonus_30m", "bonus_30m", "com.android.chrome"),
        )
        assertEquals(
            BreakGlassOutcome.UNAVAILABLE,
            redeemer(acts = throwing).apply("code-dns_pause_15m", "dns_pause_15m", ""),
        )
        assertTrue(recorded.any { it.endsWith("(failed)") })
    }

    @Test
    fun `a package name is bounded before it reaches an action or a receipt`() {
        val long = "a".repeat(4_000)
        redeemer().apply("code-bonus_30m", "bonus_30m", long)
        assertEquals("bonus:${"a".repeat(255)}", actions.done.single())
        assertTrue("the receipt never carries the whole unbounded value", recorded.single().length < 400)
    }

    @Test
    fun `every applied redemption leaves a receipt`() {
        val redeemer = redeemer()
        redeemer.apply("code-bonus_30m", "bonus_30m", "com.android.chrome")
        redeemer.apply("code-dns_pause_15m", "dns_pause_15m", "")
        redeemer.apply("code-exit_focus", "exit_focus", "com.android.chrome")
        assertEquals(3, recorded.size)
        assertTrue(recorded.all { it.isNotBlank() })
        assertTrue("no receipt names a code", recorded.none { it.contains("code-") })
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
        assertTrue(
            "and the redeemer is only reached with the verdict the screen accepted",
            entry.contains("apply(typed, verdict, packageName)"),
        )
    }

    @Test
    fun `the device path records into the capture log and installs both DNS halves`() {
        val source = codeOnly(mainSource("java/com/jeffers/phonediary/guard/BreakGlassRedeemer.kt"))
        assertTrue(source.contains("BREAKGLASS_REDEEMED"))
        assertTrue("the dns write is installed, not imported", source.contains("DnsPause.pauseFor("))
        // The deadline and its resume live behind the same installed seam, so the window
        // ends even when the process that opened it is gone.
        val pause = codeOnly(mainSource("java/com/jeffers/phonediary/guard/ParentDnsPause.kt"))
        assertTrue(pause.contains("fun resumeExpiredIfDue("))
        assertTrue(pause.contains("store.takeExpired(nowElapsedMs, nowBootCount)"))
        assertTrue("and resuming is what puts the host back", pause.contains("resume()"))
        val app = codeOnly(mainSource("java/com/jeffers/phonediary/PhoneDiaryApplication.kt"))
        assertTrue(
            "and it is installed at process start, or the scope can never work",
            app.contains("DnsPause.install("),
        )
        assertTrue(app.contains("DnsPause.installResume("))
        assertTrue(app.contains("PrivateDnsManager.pauseForBreakGlass("))
        assertTrue(app.contains("PrivateDnsManager.resumeBreakGlassPause("))
        assertTrue("and the deadline is asked at start, not only by a timer", app.contains("DnsPause.resumeExpiredIfDue("))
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
