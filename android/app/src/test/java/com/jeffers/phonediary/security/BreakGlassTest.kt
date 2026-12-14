package com.jeffers.phonediary.security

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The break-glass code, against the RFCs and against the other two implementations.
 *
 * The vectors come from `contracts/breakglass-vectors.json`, which the portal's Node test
 * and the SQL pgTAP suite also read. Three implementations that each test only themselves
 * can disagree for months; one fixture that all three must reproduce is what makes the
 * phone and the server agree on the digits a parent reads out.
 *
 * The behaviour tests below are the ones a device test cannot reach cheaply: drift, replay
 * and the lockout ladder are clock-driven and would otherwise need a phone and patience.
 */
class BreakGlassTest {
    private val vectors: Map<String, JsonElement> =
        Json
            .parseToJsonElement(File("../../contracts/breakglass-vectors.json").readText())
            .jsonObject

    private fun hex(value: String): ByteArray = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    /** Step 1000 starts at second 30 000, so this is inside it. */
    private val step = 1000L
    private val insideStepMillis = step * BreakGlass.PERIOD_SECONDS * 1000L + 15_000L

    private fun seed(): ByteArray = hex(vectors["device"]!!.jsonObject["seed_hex"]!!.jsonPrimitive.content)

    private fun deviceId(): String = vectors["device"]!!.jsonObject["device_id"]!!.jsonPrimitive.content

    private fun accepted(
        typed: String,
        state: BreakGlassState = BreakGlassState(),
        wallMillis: Long = insideStepMillis,
        nowElapsedMillis: Long = 1_000L,
        scopes: List<String> = BreakGlass.DEVICE_SCOPES,
        nowBootCount: Long = 7L,
    ): BreakGlassVerdict =
        BreakGlass.verify(
            typed,
            seed(),
            deviceId(),
            scopes,
            state,
            wallMillis,
            nowElapsedMillis,
            nowBootCount,
        )

    @Test
    fun `HKDF matches RFC 5869 test case 1`() {
        val rfc = vectors["rfc5869"]!!.jsonObject
        val okm =
            BreakGlass.hkdfSha256(
                hex(rfc["ikm_hex"]!!.jsonPrimitive.content),
                hex(rfc["salt_hex"]!!.jsonPrimitive.content),
                hex(rfc["info_hex"]!!.jsonPrimitive.content),
            )
        assertEquals(rfc["okm32_hex"]!!.jsonPrimitive.content, okm.joinToString("") { "%02x".format(it) })
    }

    @Test
    fun `TOTP matches the RFC 6238 SHA-256 vectors at eight digits`() {
        val rfc = vectors["rfc6238"]!!.jsonObject
        val key = rfc["key_ascii"]!!.jsonPrimitive.content.toByteArray(Charsets.UTF_8)
        for (case in rfc["cases"]!!.jsonArray) {
            val entry = case.jsonObject
            val counter = entry["counter"]!!.jsonPrimitive.content.toLong()
            assertEquals("counter $counter", entry["code"]!!.jsonPrimitive.content, BreakGlass.code(key, counter))
        }
    }

    @Test
    fun `every scope derives its own key and code, and all three agree`() {
        val device = vectors["device"]!!.jsonObject
        for (scope in device["scopes"]!!.jsonArray) {
            val name = scope.jsonObject["scope"]!!.jsonPrimitive.content
            val key = BreakGlass.scopeKey(seed(), deviceId(), name)
            assertEquals(
                "$name key",
                scope.jsonObject["key_hex"]!!.jsonPrimitive.content,
                key.joinToString("") { "%02x".format(it) },
            )
            assertEquals(
                "$name code",
                scope.jsonObject["code"]!!.jsonPrimitive.content,
                BreakGlass.code(key, step),
            )
        }
    }

    @Test
    fun `a code is accepted inside its own step, one step early, and one step late`() {
        for (offset in -1L..1L) {
            val code = BreakGlass.code(BreakGlass.scopeKey(seed(), deviceId(), "bonus_30m"), step + offset)
            val verdict = accepted(code, wallMillis = insideStepMillis)
            assertTrue("offset $offset should be accepted: $verdict", verdict is BreakGlassVerdict.Accepted)
            assertEquals("bonus_30m", (verdict as BreakGlassVerdict.Accepted).scope)
        }
    }

    @Test
    fun `a code two steps away is refused`() {
        val code = BreakGlass.code(BreakGlass.scopeKey(seed(), deviceId(), "bonus_30m"), step + 2)
        assertTrue(accepted(code) is BreakGlassVerdict.WrongCode)
    }

    @Test
    fun `the same code cannot open two blocks`() {
        val code = BreakGlass.code(BreakGlass.scopeKey(seed(), deviceId(), "bonus_30m"), step)
        val first = accepted(code)
        assertTrue(first is BreakGlassVerdict.Accepted)
        val spent = (first as BreakGlassVerdict.Accepted).state
        val second = accepted(code, state = spent) as BreakGlassVerdict.Replayed
        assertEquals("a replay does not advance the failure count", 0, second.state.failures)
    }

    @Test
    fun `a scope's code does not spend as another scope`() {
        val bonus = BreakGlass.code(BreakGlass.scopeKey(seed(), deviceId(), "bonus_30m"), step)
        assertTrue(
            "a bonus code must not be accepted when only the pause scope is offered",
            accepted(bonus, scopes = listOf("dns_pause_15m")) is BreakGlassVerdict.WrongCode,
        )
    }

    @Test
    fun `the lockout ladder is three, five and eight failures`() {
        assertEquals(0L, BreakGlass.lockoutMillis(2))
        assertEquals(30_000L, BreakGlass.lockoutMillis(3))
        assertEquals(30_000L, BreakGlass.lockoutMillis(4))
        assertEquals(300_000L, BreakGlass.lockoutMillis(5))
        assertEquals(1_800_000L, BreakGlass.lockoutMillis(8))
        assertEquals(1_800_000L, BreakGlass.lockoutMillis(40))
    }

    @Test
    fun `three wrong codes arm a lockout that the next attempt meets`() {
        var state = BreakGlassState()
        repeat(3) {
            val verdict = accepted("00000000", state = state)
            assertTrue(verdict is BreakGlassVerdict.WrongCode)
            state = (verdict as BreakGlassVerdict.WrongCode).state
        }
        assertEquals(3, state.failures)
        assertEquals(1_000L + 30_000L, state.lockedUntilElapsedMillis)

        val blocked = accepted("00000000", state = state)
        assertTrue(blocked is BreakGlassVerdict.Locked)
        assertEquals(30_000L, (blocked as BreakGlassVerdict.Locked).remainingMillis)
    }

    @Test
    fun `the lockout lapses with monotonic time, and a right code clears it`() {
        val one = accepted("00000000", state = BreakGlassState()) as BreakGlassVerdict.WrongCode
        val two = accepted("00000000", state = one.state) as BreakGlassVerdict.WrongCode
        val three = accepted("00000000", state = two.state) as BreakGlassVerdict.WrongCode

        val later =
            accepted(
                BreakGlass.code(BreakGlass.scopeKey(seed(), deviceId(), "bonus_30m"), step),
                state = three.state,
                nowElapsedMillis = three.state.lockedUntilElapsedMillis + 1,
            )
        assertTrue("a lapsed lockout accepts a good code: $later", later is BreakGlassVerdict.Accepted)
        val cleared = later as BreakGlassVerdict.Accepted
        assertEquals(0, cleared.state.failures)
        assertEquals(0L, cleared.state.lockedUntilElapsedMillis)
    }

    @Test
    fun `a code read out loud may carry spaces`() {
        assertEquals("12345678", BreakGlass.digitsOnly("1234 5678"))
        assertEquals("12345678", BreakGlass.digitsOnly("1234-5678"))
        assertEquals(8, BreakGlass.digitsOnly("123456789012").length)
    }

    @Test
    fun `a lockout does not survive a reboot`() {
        // Eight wrong codes arm the thirty-minute rung on the boot that saw them. The clock
        // advances past each rung so the ladder is climbed rather than met.
        var state = BreakGlassState()
        var elapsed = 1_000L
        repeat(8) {
            val verdict = accepted("00000000", state = state, nowElapsedMillis = elapsed, nowBootCount = 7L)
            state = (verdict as BreakGlassVerdict.WrongCode).state
            elapsed += 3_600_000L
        }
        assertEquals(1_800_000L, BreakGlass.lockoutMillis(state.failures))
        assertEquals(7L, state.lockedBootCount)
        assertEquals(elapsed - 3_600_000L + 1_800_000L, state.lockedUntilElapsedMillis)

        // Same phone, one reboot later: elapsedRealtime restarted, so the deadline describes
        // a clock that no longer exists. Before this, the old deadline was compared against
        // the new uptime and the phone stayed locked for as long as it had been up (R12-CR-07).
        val afterReboot = accepted("00000000", state = state, nowElapsedMillis = 2_000L, nowBootCount = 8L)
        assertTrue("a reboot must not carry the lockout over: $afterReboot", afterReboot !is BreakGlassVerdict.Locked)
        // The new verdict is a fresh failure on the new boot, not a remainder of the old one.
        val fresh = (afterReboot as BreakGlassVerdict.WrongCode).state
        assertEquals(8L, fresh.lockedBootCount)
        assertEquals(2_000L + 1_800_000L, fresh.lockedUntilElapsedMillis)
    }

    @Test
    fun `a lockout is clamped to the ceiling of its own failure count`() {
        // A deadline that somehow points far into the future cannot outlast its own rung.
        val state =
            BreakGlassState(
                failures = 3,
                lockedUntilElapsedMillis = 9_000_000L,
                lockedBootCount = 7L,
            )
        val blocked = accepted("00000000", state = state, nowElapsedMillis = 1_000L)
        assertTrue(blocked is BreakGlassVerdict.Locked)
        assertEquals(30_000L, (blocked as BreakGlassVerdict.Locked).remainingMillis)
    }

    @Test
    fun `a lockout with no boot on record is never honoured`() {
        // Written by a build that did not record the boot. Honouring it is exactly the
        // multi-day lockout this field exists to prevent.
        val state =
            BreakGlassState(
                failures = 3,
                lockedUntilElapsedMillis = 31_000L,
                lockedBootCount = BreakGlass.UNKNOWN_BOOT,
            )
        assertTrue(accepted("00000000", state = state) !is BreakGlassVerdict.Locked)
    }

    @Test
    fun `a wrong code records which boot armed the lockout`() {
        var state = BreakGlassState()
        repeat(3) { state = (accepted("00000000", state = state, nowBootCount = 12L) as BreakGlassVerdict.WrongCode).state }
        assertEquals(12L, state.lockedBootCount)
        assertTrue(accepted("00000000", state = state, nowBootCount = 12L) is BreakGlassVerdict.Locked)
    }

    @Test
    fun `a short code is a wrong code, not a crash`() {
        assertTrue(accepted("1234") is BreakGlassVerdict.WrongCode)
        assertTrue(accepted("") is BreakGlassVerdict.WrongCode)
    }
}
