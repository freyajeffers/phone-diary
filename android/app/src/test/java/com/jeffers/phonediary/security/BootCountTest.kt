package com.jeffers.phonediary.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The boot identity's promise: it moves once per boot, it never moves backwards, and a record that
 * was edited is reported rather than believed (R12-CR-07).
 *
 * The cases are the ones a phone actually meets: a fresh install, an ordinary reboot, a reboot the
 * settings provider cannot report (only the monotonic reading restarts), a second read in the same
 * boot, an edited count, a record restored from an older copy, a platform count that went backwards,
 * and a preferences file whose contents no longer open.
 */
class BootCountTest {
    private val store = InMemoryStore()

    private fun identify(
        elapsed: Long,
        platform: Long,
    ): BootIdentity = BootCount.identify(store, elapsed, platform)

    @Test
    fun `a fresh install starts at one`() {
        val first = identify(elapsed = 1_000L, platform = 4L)

        assertEquals(5L, first.count)
        assertFalse(first.tampered)
    }

    @Test
    fun `a changed platform count is one new boot`() {
        identify(elapsed = 1_000L, platform = 4L)

        val rebooted = identify(elapsed = 500L, platform = 5L)

        assertEquals(6L, rebooted.count)
        assertFalse(rebooted.tampered)
    }

    @Test
    fun `a restarted monotonic reading is a boot even when the platform will not say`() {
        identify(elapsed = 500_000L, platform = 4L)

        // No platform answer, but elapsedRealtime went back to a few seconds: that is a reboot.
        val rebooted = identify(elapsed = 2_000L, platform = BootCount.UNKNOWN)

        assertEquals(6L, rebooted.count)
        assertFalse(rebooted.tampered)
    }

    @Test
    fun `a second read in the same boot does not count again`() {
        identify(elapsed = 1_000L, platform = 4L)

        val again = identify(elapsed = 60_000L, platform = 4L)
        val onceMore = identify(elapsed = 120_000L, platform = 4L)

        assertEquals(5L, again.count)
        assertEquals(5L, onceMore.count)
    }

    @Test
    fun `an edited count is reported, not believed`() {
        identify(elapsed = 1_000L, platform = 4L)
        // Someone rewrites the record to a smaller number, leaving the high-water mark alone.
        store.force(BootCount.KEY_RECORD, "2|1000|4")

        val after = identify(elapsed = 2_000L, platform = 4L)

        assertTrue(after.tampered)
        assertTrue("counting forward from what was known", after.count > 5L)
    }

    @Test
    fun `a record restored from an older copy is reported`() {
        identify(elapsed = 1_000L, platform = 4L)
        val older = store.raw(BootCount.KEY_RECORD)

        identify(elapsed = 10L, platform = 5L)
        identify(elapsed = 10L, platform = 6L)
        // Put the old copy back: its count is below the high-water mark.
        store.force(BootCount.KEY_RECORD, older ?: error("no earlier record was written"))

        val after = identify(elapsed = 20L, platform = 6L)

        assertTrue(after.tampered)
        assertTrue(after.count > 6L)
    }

    @Test
    fun `a platform count that goes backwards is reported`() {
        identify(elapsed = 1_000L, platform = 9L)

        val after = identify(elapsed = 2_000L, platform = 3L)

        assertTrue(after.tampered)
    }

    @Test
    fun `a deleted record with a surviving high-water mark is reported`() {
        identify(elapsed = 1_000L, platform = 4L)
        store.remove(BootCount.KEY_RECORD)

        val after = identify(elapsed = 2_000L, platform = 4L)

        assertTrue(after.tampered)
        assertTrue(after.count > 5L)
    }

    @Test
    fun `a record that does not open is reported`() {
        identify(elapsed = 1_000L, platform = 4L)
        store.unreadable = setOf(BootCount.KEY_RECORD)

        val after = identify(elapsed = 2_000L, platform = 4L)

        assertTrue(after.tampered)
    }

    @Test
    fun `a first read is not tampering`() {
        assertFalse(identify(elapsed = 0L, platform = BootCount.UNKNOWN).tampered)
    }

    @Test
    fun `an encoded identity round-trips, and an impossible one is refused`() {
        val identity = BootIdentity(7L, 123L, 4L)

        assertEquals(identity, BootIdentity.parse(identity.encode()))
        assertNull("a count below one is an edit, not a boot", BootIdentity.parse("0|123|4"))
        assertNull("a negative elapsed reading is not a reading", BootIdentity.parse("7|-1|4"))
        assertNull(BootIdentity.parse("7|123"))
        assertNull(BootIdentity.parse(null))
        assertNotEquals(identity.encode(), BootIdentity(7L, 124L, 4L).encode())
    }

    /** The store's rules under test, in memory: sealing is the vault's job, not this object's. */
    private class InMemoryStore : BootCount.Store {
        private val values = mutableMapOf<String, String>()
        var unreadable: Set<String> = emptySet()

        override fun read(key: String): String? = values[key]

        override fun unreadable(key: String): Boolean = key in unreadable

        override fun write(
            key: String,
            value: String,
            durable: Boolean,
        ) {
            values[key] = value
            unreadable = unreadable - key
        }

        fun raw(key: String): String? = values[key]

        fun force(
            key: String,
            value: String,
        ) {
            values[key] = value
        }

        fun remove(key: String) {
            values.remove(key)
        }
    }
}
