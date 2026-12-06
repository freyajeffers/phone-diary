package com.jeffers.phonediary.sync

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One sync envelope in flight at a time (§16.6 of the sync protocol).
 *
 * Two passes could already overlap — a resume, a WorkManager dispatch and the guarded block
 * screen each call [performSync] directly — and the overlap is not cosmetic. The queue is
 * read with `EventStore.peek()` and advanced with `EventStore.removeFirst()`, so two passes
 * that peek the same list each upload it and each trim it: the second trim deletes events
 * that were never in the second envelope, and once deleted they are gone from the diary.
 *
 * A second cycle therefore waits for the first to finish, which is what the protocol already
 * said and what this object now enforces. Waiting rather than dropping matters for the
 * caller: "check in now" means now, so the later pass must still run, just not beside the
 * earlier one.
 */
internal object SyncGate {
    private val mutex = Mutex()

    /** Runs [block] with no other pass running; a caller that arrives mid-pass waits. */
    suspend fun <T> run(block: suspend () -> T): T = mutex.withLock { block() }
}
