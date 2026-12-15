package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * R6-05: a chat message is not a state, once the child has agreed to share its text.
 *
 * The queue's old rule — one row per notification key, rewritten in place — is right while the
 * text is withheld (the only thing that changes is a counter) and wrong the moment the text is
 * shared: replacing the row deletes words the child agreed to share and a parent may already
 * have read. These assertions pin both halves, including the cap.
 */
class ThreadAppendTest {
    @Test
    fun `an empty conversation always appends`() {
        assertEquals(
            ThreadAppend.Plan(ThreadAppend.Action.APPEND),
            ThreadAppend.plan(existingHashes = emptyList(), freshHash = "h1", textConsented = false),
        )
        assertEquals(
            ThreadAppend.Plan(ThreadAppend.Action.APPEND),
            ThreadAppend.plan(existingHashes = emptyList(), freshHash = null, textConsented = true),
        )
    }

    @Test
    fun `without consent the same conversation stays one row`() {
        // A re-post of the same content is not a new event.
        assertEquals(
            ThreadAppend.Plan(ThreadAppend.Action.UNCHANGED),
            ThreadAppend.plan(existingHashes = listOf("h1"), freshHash = "h1", textConsented = false),
        )
        // Different content rewrites the row rather than growing the queue.
        assertEquals(
            ThreadAppend.Plan(ThreadAppend.Action.REPLACE_OLDEST),
            ThreadAppend.plan(existingHashes = listOf("h1"), freshHash = "h2", textConsented = false),
        )
    }

    @Test
    fun `with consent every distinct message is its own row`() {
        assertEquals(
            ThreadAppend.Plan(ThreadAppend.Action.APPEND),
            ThreadAppend.plan(existingHashes = listOf("h1"), freshHash = "h2", textConsented = true),
        )
        // A repeat of something already queued is still not a new message.
        assertEquals(
            ThreadAppend.Plan(ThreadAppend.Action.UNCHANGED),
            ThreadAppend.plan(existingHashes = listOf("h1", "h2"), freshHash = "h2", textConsented = true),
        )
    }

    @Test
    fun `a row written before content hashes existed counts as distinct`() {
        // Guessing that an unhashed row has the same words would lose the new message; keeping
        // both costs one row.
        assertEquals(
            ThreadAppend.Plan(ThreadAppend.Action.APPEND),
            ThreadAppend.plan(existingHashes = listOf(null), freshHash = "h1", textConsented = true),
        )
    }

    @Test
    fun `the per-thread cap evicts exactly what it must and no more`() {
        val full = (1..ThreadAppend.MAX_ENTRIES_PER_THREAD).map { "h$it" }
        assertEquals(
            ThreadAppend.Plan(ThreadAppend.Action.APPEND, evict = 1),
            ThreadAppend.plan(existingHashes = full, freshHash = "fresh", textConsented = true),
        )
        // One short of the cap: inserting reaches it exactly, so nothing is lost.
        assertEquals(
            ThreadAppend.Plan(ThreadAppend.Action.APPEND, evict = 0),
            ThreadAppend.plan(existingHashes = full.drop(1), freshHash = "fresh", textConsented = true),
        )
        // Two over: two rows go, and the receipt the queue writes says so.
        assertEquals(
            ThreadAppend.Plan(ThreadAppend.Action.APPEND, evict = 3),
            ThreadAppend.plan(
                existingHashes = full + full.map { "$it-again" }.take(2),
                freshHash = "fresh",
                textConsented = true,
            ),
        )
    }

    @Test
    fun `a nonsense cap cannot evict the row being written`() {
        assertEquals(
            ThreadAppend.Plan(ThreadAppend.Action.APPEND, evict = 1),
            ThreadAppend.plan(existingHashes = listOf("h1"), freshHash = "h2", textConsented = true, cap = 0),
        )
    }
}
