package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class PhoneDiaryApiTest {
    @Test
    fun `auth 422 maps to unauthenticated and preserves GoTrue error code`() {
        withHttpResponse(
            status = 422,
            body = """{"code":422,"error_code":"anonymous_provider_disabled","msg":"Anonymous sign-ins are disabled"}""",
        ) { baseUrl ->
            val exception =
                runCatching { PhoneDiaryApi(baseUrl, "test-key").signInAnonymously() }
                    .exceptionOrNull()

            assertTrue(exception is ApiException)
            assertEquals(ApiError.UNAUTHENTICATED, (exception as ApiException).error)
            assertEquals("anonymous_provider_disabled", exception.rawCode)
        }
    }

    @Test
    fun `RPC 422 remains a policy error`() {
        withHttpResponse(
            status = 422,
            body = """{"code":"PT422","message":"invalid policy"}""",
        ) { baseUrl ->
            val api = PhoneDiaryApi(baseUrl, "test-key")
            api.restoreSession(Session("test-token", null, "user-id", 0L))
            val exception = runCatching { api.renameDevice("device-id", "Phone") }.exceptionOrNull()

            assertTrue(exception is ApiException)
            assertEquals(ApiError.POLICY_INVALID, (exception as ApiException).error)
        }
    }

    @Test
    fun `concurrent refresh calls share one GoTrue rotation`() {
        ServerSocket(0).use { server ->
            val requests = AtomicInteger()
            val firstRequest = CountDownLatch(1)
            val releaseResponses = CountDownLatch(1)
            val started = CountDownLatch(2)
            val start = CountDownLatch(1)
            val handlers = Collections.synchronizedList(mutableListOf<Thread>())
            val response =
                """{"access_token":"new-access","refresh_token":"new-refresh","expires_at":4102444800,"user":{"id":"user-id"}}"""

            val acceptor =
                thread(start = true) {
                    try {
                        while (!server.isClosed) {
                            val socket = server.accept()
                            val handler =
                                thread(start = true) {
                                    socket.use { accepted ->
                                        val reader =
                                            BufferedReader(
                                                InputStreamReader(accepted.getInputStream(), StandardCharsets.UTF_8),
                                            )
                                        val contentLength = readHeaders(reader)
                                        repeat(contentLength) { reader.read() }
                                        requests.incrementAndGet()
                                        firstRequest.countDown()
                                        releaseResponses.await(5, TimeUnit.SECONDS)
                                        val bytes = response.toByteArray(StandardCharsets.UTF_8)
                                        accepted.getOutputStream().bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                                            writer.write("HTTP/1.1 200 OK\r\n")
                                            writer.write("Content-Type: application/json\r\n")
                                            writer.write("Content-Length: ${bytes.size}\r\n")
                                            writer.write("Connection: close\r\n")
                                            writer.write("\r\n")
                                            writer.write(response)
                                        }
                                    }
                                }
                            handlers += handler
                        }
                    } catch (_: Exception) {
                        // Closing the server socket ends the accept loop after the test.
                    }
                }

            val apiOne = PhoneDiaryApi("http://127.0.0.1:${server.localPort}", "test-key")
            val apiTwo = PhoneDiaryApi("http://127.0.0.1:${server.localPort}", "test-key")
            apiOne.restoreSession(Session("old-access", "old-refresh", "user-id", 0L))
            apiTwo.restoreSession(Session("old-access", "old-refresh", "user-id", 0L))
            val results = arrayOfNulls<Session>(2)
            val workers =
                (0..1).map { index ->
                    thread(start = true) {
                        started.countDown()
                        start.await()
                        results[index] = if (index == 0) apiOne.refreshSession() else apiTwo.refreshSession()
                    }
                }

            assertTrue("both refresh callers started", started.await(2, TimeUnit.SECONDS))
            start.countDown()
            assertTrue("the first refresh request arrived", firstRequest.await(2, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500)
            while (requests.get() < 2 && System.nanoTime() < deadline) {
                Thread.yield()
            }
            assertEquals("only one refresh request may rotate the token", 1, requests.get())

            releaseResponses.countDown()
            workers.forEach { it.join(2_000) }
            assertEquals(results[0], results[1])
            assertEquals("new-access", results[0]?.accessToken)
            assertEquals("new-refresh", results[0]?.refreshToken)
            assertEquals("new-access", apiOne.session?.accessToken)
            assertEquals("new-access", apiTwo.session?.accessToken)

            server.close()
            handlers.toList().forEach { it.join(2_000) }
            acceptor.join(2_000)
        }
    }

    private fun withHttpResponse(
        status: Int,
        body: String,
        block: (String) -> Unit,
    ) {
        ServerSocket(0).use { server ->
            val worker =
                thread(start = true) {
                    server.accept().use { socket ->
                        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                        val contentLength = readHeaders(reader)
                        repeat(contentLength) { reader.read() }
                        val bytes = body.toByteArray(StandardCharsets.UTF_8)
                        socket.getOutputStream().bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                            writer.write("HTTP/1.1 $status Test\r\n")
                            writer.write("Content-Type: application/json\r\n")
                            writer.write("Content-Length: ${bytes.size}\r\n")
                            writer.write("Connection: close\r\n")
                            writer.write("\r\n")
                            writer.write(body)
                        }
                    }
                }
            try {
                block("http://127.0.0.1:${server.localPort}")
            } finally {
                server.close()
                worker.join()
            }
        }
    }

    private fun readHeaders(reader: BufferedReader): Int {
        var contentLength = 0
        while (true) {
            val line = reader.readLine() ?: return contentLength
            if (line.isEmpty()) return contentLength
            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                contentLength = line.substringAfter(':').trim().toInt()
            }
        }
    }
}
