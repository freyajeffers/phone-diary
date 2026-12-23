package com.jeffers.phonediary.screens

import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * What a scanned square actually does to the phone: the real [startPairing] spends a code
 * against a local HTTP server, handed the same reading a Continue tap would submit.
 *
 * The point of the file is the count. A single-use code is spent once, so the two races the
 * card names -- a scan event delivered twice, and a scan arriving while an attempt is in
 * flight -- are asserted as "one attempt, one code", not as "the screen looked busy". The
 * server is gated so an attempt is provably still running when the second scan arrives:
 * without the gate the first attempt could finish between the two calls, and the test
 * would pass for the wrong reason.
 */
@RunWith(RobolectricTestRunner::class)
class PairingSubmissionTest {
    private lateinit var server: HttpServer
    private val requests = AtomicInteger(0)

    /** Held by the test to keep the server's answer pending; released in [stop]. */
    private val gate = CountDownLatch(1)

    @Before
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange: HttpExchange ->
            requests.incrementAndGet()
            exchange.requestBody.use { it.readBytes() }
            gate.await(60, TimeUnit.SECONDS)
            // The server's own refusal, in the envelope the client reads.
            val body = """{"ok":false,"code":"NOT_FOUND","error":"NOT_FOUND"}""".toByteArray()
            exchange.sendResponseHeaders(404, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        // The handler blocks on the gate, so the server needs a thread that is not the one
        // the test thread will block on next.
        server.executor = Executors.newCachedThreadPool()
        server.start()
    }

    @After
    fun stop() {
        gate.countDown()
        server.stop(0)
    }

    private fun submit(
        run: PairingRun.Holder,
        code: String = "ABCD2345",
        onState: (PairState) -> Unit = {},
    ): Boolean =
        startPairing(
            context = ApplicationProvider.getApplicationContext(),
            code = code,
            consented = true,
            recoveryOnly = false,
            run = run,
            onState = onState,
            onPaired = {},
        )

    @Test
    fun `a scanned code is spent through the same submission the button makes`() {
        runBlocking {
            val holder = PairingRun.holder(this)
            var accepted: ScanReading.Usable? = null
            val consumer =
                ScanConsumer(
                    attemptInFlight = { holder.active != null },
                    onAccepted = { reading ->
                        accepted = reading
                        submit(holder, reading.code)
                    },
                )

            consumer.consume("phonediary://pair?code=ABCD2345")

            assertEquals("ABCD2345", accepted?.code)
            assertTrue("the attempt was started", holder.active != null)
            holder.active?.cancel()
        }
    }

    @Test
    fun `a scan while an attempt is in flight reaches neither the server nor a second run`() {
        runBlocking {
            val holder = PairingRun.holder(this)
            val starts = AtomicInteger(0)
            val consumer =
                ScanConsumer(
                    attemptInFlight = { holder.active != null },
                    onAccepted = { reading ->
                        if (submit(holder, reading.code)) starts.incrementAndGet()
                    },
                )

            consumer.consume("phonediary://pair?code=ABCD2345")
            // The handler is blocked on the gate, so the attempt is in flight for certain.
            val inFlight = requests.get()
            consumer.consume("phonediary://pair?code=EFGH2345")

            assertEquals("one attempt, one code", 1, starts.get())
            assertEquals("and the second scan sent nothing", inFlight, requests.get())
            holder.active?.cancel()
        }
    }

    /** A rejected scan is never submitted, so the server is never asked about it. */
    @Test
    fun `an invalid square is not sent anywhere`() {
        runBlocking {
            val holder = PairingRun.holder(this)
            var refused = ""
            val consumer =
                ScanConsumer(
                    attemptInFlight = { holder.active != null },
                    onAccepted = { reading -> submit(holder, reading.code) },
                    onRefused = { refused = it },
                )

            consumer.consume("ABCD0O45")

            assertTrue(refused.isNotEmpty())
            assertEquals("nothing was spent", 0, requests.get())
            assertNull("and no attempt was started", holder.active)
        }
    }
}
