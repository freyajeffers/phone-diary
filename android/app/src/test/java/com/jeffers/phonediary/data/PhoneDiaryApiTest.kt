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
    fun `anonymous sign-in rejects a session without a refresh token`() {
        withHttpResponse(
            status = 200,
            body = """{"access_token":"access-only","user":{"id":"user-id"}}""",
        ) { baseUrl ->
            val exception =
                runCatching {
                    PhoneDiaryApi(baseUrl, "test-key", allowCleartext = true).signInAnonymously()
                }.exceptionOrNull()
            assertTrue(exception is ApiException)
            assertEquals(ApiError.AUTH_SESSION_INVALID, (exception as ApiException).error)
            assertEquals("missing_refresh_token", exception.rawCode)
        }
    }

    @Test
    fun `auth 422 maps to unauthenticated and preserves GoTrue error code`() {
        withHttpResponse(
            status = 422,
            body = """{"code":422,"error_code":"anonymous_provider_disabled","msg":"Anonymous sign-ins are disabled"}""",
        ) { baseUrl ->
            val exception =
                runCatching { api(baseUrl).signInAnonymously() }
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
            val api = api(baseUrl)
            api.restoreSession(Session("test-token", null, "user-id", 0L))
            val exception = runCatching { api.renameDevice("device-id", "Phone") }.exceptionOrNull()

            assertTrue(exception is ApiException)
            assertEquals(ApiError.POLICY_INVALID, (exception as ApiException).error)
        }
    }

    @Test
    fun `registerPush sends the authenticated five-field RPC contract`() {
        ServerSocket(0).use { server ->
            val requestLine = arrayOfNulls<String>(1)
            val headers = mutableListOf<String>()
            val body = arrayOfNulls<String>(1)
            val worker =
                thread(start = true) {
                    server.accept().use { socket ->
                        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                        requestLine[0] = reader.readLine()
                        var contentLength = 0
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            headers += line
                            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                contentLength = line.substringAfter(':').trim().toInt()
                            }
                        }
                        body[0] = CharArray(contentLength) { reader.read().toChar() }.concatToString()
                        val response = "{}"
                        socket.getOutputStream().bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                            writer.write("HTTP/1.1 200 OK\\r\\nContent-Length: 2\\r\\nConnection: close\\r\\n\\r\\n{}")
                        }
                    }
                }

            val api = api("http://127.0.0.1:${server.localPort}")
            api.restoreSession(Session("test-token", null, "device-user", 0L))
            api.registerPush(
                distributor = "org.example.distributor",
                endpoint = "https://push.example.test/endpoint",
                authSecret = "T".repeat(12),
                p256dh = "B".repeat(87),
                auth = "A".repeat(22),
            )
            worker.join(2_000)

            assertEquals("POST /rest/v1/rpc/rpc_register_push_v1 HTTP/1.1", requestLine[0])
            assertTrue(headers.any { it.equals("Authorization: Bearer test-token", ignoreCase = true) })
            val expectedAuthSecret = "T".repeat(12)
            val expectedP256dh = "B".repeat(87)
            val expectedAuth = "A".repeat(22)
            val expectedBody =
                """{"p_distributor":"org.example.distributor","p_endpoint":"https://push.example.test/endpoint","p_auth_secret":"$expectedAuthSecret","p_p256dh":"$expectedP256dh","p_auth":"$expectedAuth"}"""
            assertEquals(expectedBody, body[0])
        }
    }

    @Test
    fun `unregisterPush uses the authenticated device RPC`() {
        withHttpResponse(status = 200, body = "{\"ok\":true}") { baseUrl ->
            val api = api(baseUrl)
            api.restoreSession(Session("test-token", null, "device-user", 0L))
            api.unregisterPush()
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

            val apiOne = api("http://127.0.0.1:${server.localPort}")
            val apiTwo = api("http://127.0.0.1:${server.localPort}")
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

    @Test
    fun `the latest time request is read from the device's own rows`() {
        ServerSocket(0).use { server ->
            val requestLine = arrayOfNulls<String>(1)
            val worker =
                thread(start = true) {
                    server.accept().use { socket ->
                        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                        requestLine[0] = reader.readLine()
                        readHeaders(reader)
                        val body = """[{"state":"denied"}]"""
                        val bytes = body.toByteArray(StandardCharsets.UTF_8)
                        socket.getOutputStream().bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                            writer.write("HTTP/1.1 200 OK\r\n")
                            writer.write("Content-Type: application/json\r\n")
                            writer.write("Content-Length: ${bytes.size}\r\n")
                            writer.write("Connection: close\r\n")
                            writer.write("\r\n")
                            writer.write(body)
                        }
                    }
                }

            val api = api("http://127.0.0.1:${server.localPort}")
            api.restoreSession(Session("test-token", null, "device-user", 0L))
            val state = api.latestTimeRequestState("com.example.game")

            assertEquals("denied", state)
            val line = requestLine[0].orEmpty()
            assertTrue(line, line.startsWith("GET /rest/v1/time_requests?"))
            assertTrue("the read asks for the state only", line.contains("select=state"))
            assertTrue("the read is scoped to the package", line.contains("package_name=eq.com.example.game"))
            assertTrue("the newest row wins", line.contains("order=created_at.desc"))
            assertTrue(line.contains("limit=1"))
            server.close()
            worker.join()
        }
    }

    @Test
    fun `a time request the phone cannot read leaves the screen where it was`() {
        withHttpResponse(status = 200, body = "[]") { baseUrl ->
            val api = api(baseUrl)
            api.restoreSession(Session("test-token", null, "device-user", 0L))

            assertEquals(null, api.latestTimeRequestState("com.example.game"))
        }
    }

    /**
     * A client pointed at this test's own loopback server.
     *
     * The production default refuses a plaintext backend outright (R10-NET-01), so a JVM test
     * that talks to `127.0.0.1` has to say that this is a development-shaped caller. Saying it
     * here, once, keeps the guard strict everywhere else instead of relaxing it for the build.
     */
    private fun api(baseUrl: String): PhoneDiaryApi = PhoneDiaryApi(baseUrl, "test-key", allowCleartext = true)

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
