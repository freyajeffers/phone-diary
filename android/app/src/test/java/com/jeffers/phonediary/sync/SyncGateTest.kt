package com.jeffers.phonediary.sync

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The single-flight rule from §16.6 of the sync protocol.
 *
 * The queue is read with `EventStore.peek()` and advanced with `EventStore.removeFirst()`, so
 * two overlapping passes both upload the same events and both trim them; the second trim
 * deletes events that were never in its envelope. These tests are the guard against that
 * being reintroduced by the next caller that thinks a sync is just a function call.
 */
class SyncGateTest {
    @Test
    fun `a second pass waits for the first to finish`() =
        runTest {
            var active = 0
            var deepest = 0
            val finished = mutableListOf<Int>()

            val first =
                launch {
                    SyncGate.run {
                        active++
                        deepest = maxOf(deepest, active)
                        delay(1_000)
                        finished += 1
                        active--
                    }
                }
            val second =
                launch {
                    SyncGate.run {
                        active++
                        deepest = maxOf(deepest, active)
                        delay(10)
                        finished += 2
                        active--
                    }
                }

            first.join()
            second.join()

            assertEquals("two passes ran at the same time", 1, deepest)
            assertEquals("the second pass ran before the first finished", listOf(1, 2), finished)
        }

    @Test
    fun `the gate returns what the pass returned`() =
        runTest {
            assertEquals("value", SyncGate.run { "value" })
        }

    @Test
    fun `an exception in a pass does not leave the gate closed`() =
        runTest {
            var threw = false
            try {
                SyncGate.run<Unit> { throw IllegalStateException("pass failed") }
            } catch (expected: IllegalStateException) {
                threw = true
            }
            assertEquals(true, threw)

            var ran = false
            SyncGate.run { ran = true }
            assertEquals("the gate stayed closed after a failed pass", true, ran)
        }
}
