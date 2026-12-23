package com.jeffers.phonediary.security

import com.jeffers.phonediary.codeOnly
import com.jeffers.phonediary.functionBody
import com.jeffers.phonediary.mainSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R12-CR-09: the replay ledger has to be on disk before the code does anything.
 *
 * A TOTP step is spent once. If the record of spending it were still in memory when the
 * process died — after the pause was applied, before the write landed — the same eight
 * digits would open a second block on the next launch, and a parent who read one code out
 * would have given away as many blocks as the child could crash through.
 *
 * `SharedPreferences.apply()` is asynchronous, so the ordering has to be visible in the
 * source: a synchronous write, and the action applied only when it says it was written.
 */
class BreakGlassLedgerContractTest {
    private val store = codeOnly(mainSource("java/com/jeffers/phonediary/security/BreakGlassStore.kt"))
    private val entry = codeOnly(mainSource("java/com/jeffers/phonediary/guard/BreakGlassEntry.kt"))

    @Test
    fun `the attempt record is written synchronously`() {
        assertTrue("saveState must commit, not apply", store.contains(".commit()"))
        assertTrue("and say whether it landed", store.contains("fun saveState(state: BreakGlassState): Boolean"))
        assertFalse(
            "an apply() here is a write that can be lost with the process",
            functionBody(store, "fun saveState(state: BreakGlassState): Boolean").contains(".apply()"),
        )
    }

    @Test
    fun `the action is applied only after the record landed`() {
        val recordedAt = entry.indexOf("store.saveState(")
        val appliedAt = entry.indexOf("apply(typed, verdict, packageName)")
        assertTrue("the record must be written at all", recordedAt > 0)
        assertTrue("the action must be applied at all", appliedAt > 0)
        assertTrue("the record lands first", recordedAt < appliedAt)
        assertTrue(
            "and the effect is gated on the write succeeding",
            entry.contains("if (recorded) {"),
        )
    }

    @Test
    fun `the boot that armed the lockout is part of the stored state`() {
        assertTrue(store.contains("KEY_LOCKED_BOOT"))
        assertTrue(store.contains("putLong(KEY_LOCKED_BOOT"))
        assertTrue(entry.contains("nowBootCount = BootCount.read("))
    }
}
