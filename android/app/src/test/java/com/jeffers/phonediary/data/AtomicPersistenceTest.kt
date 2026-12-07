package com.jeffers.phonediary.data

import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * What happens when several parts of the app write at once.
 *
 * The JSON stores kept these properties with a process-local lock and an atomic rename;
 * the database keeps them with transactions and SQLite's single writer, which is the
 * layer that has to be proved now. Every writer here goes through the same facade the
 * app uses, so a change that moved work outside the transaction would show up as a lost
 * event or a torn policy rather than as a passing unit test.
 */
@RunWith(RobolectricTestRunner::class)
class AtomicPersistenceTest {
    @get:Rule
    val storage = StorageRule()

    @Test
    fun `concurrent event appends preserve every event`() {
        val store = EventStore(storage.database)
        val total =
            runWriters(workers = 8, writesPerWorker = 30) { worker, sequence ->
                store.append(event("event-$worker-$sequence"))
            }

        val events = store.peek(total)
        assertEquals(total, events.size)
        assertEquals(total, events.map { it.eventId }.toSet().size)
        assertEquals(total, store.size())
    }

    @Test
    fun `concurrent capture records preserve every receipt`() {
        val log = CaptureLog(storage.database)
        val total =
            runWriters(workers = 8, writesPerWorker = 30) { worker, sequence ->
                log.record(
                    type = "SCREEN_TEXT",
                    label = "app-$worker-$sequence",
                    now = 1_700_000_000_000L + worker * 1_000L + sequence,
                )
            }

        val records = log.all()
        assertEquals(total, records.size)
        assertEquals(total, records.map { it.label }.toSet().size)
    }

    @Test
    fun `concurrent policy saves never expose a half-written policy`() {
        val store = PolicyStore(storage.database)
        store.save(policy(0))
        val failure = AtomicReference<Throwable?>(null)
        val running = AtomicBoolean(true)
        val start = CountDownLatch(1)
        val writersDone = CountDownLatch(8)
        val executor = Executors.newFixedThreadPool(12)

        repeat(8) { worker ->
            executor.execute {
                try {
                    start.await()
                    repeat(40) { sequence -> store.save(policy(worker * 40 + sequence + 1)) }
                } catch (error: Throwable) {
                    failure.compareAndSet(null, error)
                } finally {
                    writersDone.countDown()
                }
            }
        }
        repeat(4) {
            executor.execute {
                try {
                    start.await()
                    while (running.get()) {
                        assertNotNull("a reader observed no policy between two saves", store.load())
                    }
                } catch (error: Throwable) {
                    failure.compareAndSet(null, error)
                }
            }
        }

        start.countDown()
        assertTrue("writers did not finish", writersDone.await(30, TimeUnit.SECONDS))
        running.set(false)
        executor.shutdown()
        assertTrue("persistence workers did not stop", executor.awaitTermination(30, TimeUnit.SECONDS))
        failure.get()?.let { throw AssertionError("concurrent policy persistence failed", it) }
        assertNotNull(store.load())
    }

    private fun event(id: String) =
        DeviceEvent(
            eventId = id,
            eventType = "SCREEN_TEXT",
            observedAt = "2026-11-30T00:00:00Z",
            payload = JsonObject(emptyMap()),
        )

    private fun policy(revision: Int) =
        StoredPolicy(
            revision = revision,
            keyId = "key",
            signingKeyPem = "pem",
            canonical = "{}",
            body = "{}",
            appliedAtEpochMillis = revision.toLong(),
        )

    private fun runWriters(
        workers: Int,
        writesPerWorker: Int,
        write: (worker: Int, sequence: Int) -> Unit,
    ): Int {
        val start = CountDownLatch(1)
        val ready = CountDownLatch(workers)
        val done = CountDownLatch(workers)
        val failure = AtomicReference<Throwable?>(null)
        val executor = Executors.newFixedThreadPool(workers)
        repeat(workers) { worker ->
            executor.execute {
                try {
                    ready.countDown()
                    start.await()
                    repeat(writesPerWorker) { sequence -> write(worker, sequence) }
                } catch (error: Throwable) {
                    failure.compareAndSet(null, error)
                } finally {
                    done.countDown()
                }
            }
        }
        assertTrue("writers did not become ready", ready.await(30, TimeUnit.SECONDS))
        start.countDown()
        assertTrue("writers did not finish", done.await(30, TimeUnit.SECONDS))
        executor.shutdown()
        assertTrue("persistence workers did not stop", executor.awaitTermination(30, TimeUnit.SECONDS))
        failure.get()?.let { throw AssertionError("concurrent persistence failed", it) }
        return workers * writesPerWorker
    }
}
