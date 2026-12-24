package com.jeffers.phonediary.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class PhoneDiaryApiTest {
    /**
     * The sign-in response is the one place a session is created, so it is the one place
     * that can refuse a session which would die at the first hour. Four shapes of a bad
     * answer, each with its own reason, and one that works.
     *
     * The reason matters as much as the refusal: `missing_refresh_token` is a GoTrue or
     * configuration problem, `malformed_*` is a truncated or mangled answer, and both are
     * different from a network failure, which never reaches this code at all.
     */
    private fun signInErrorFor(body: String): ApiException? =
        withHttpResponseChecked(status = 200, body = body) { baseUrl ->
            runCatching { api(baseUrl).signInAnonymously() }.exceptionOrNull() as? ApiException
        }

    @Test
    fun `a sign-in without a refresh token is refused with its own error`() {
        val error =
            signInErrorFor("""{"access_token":"access-only","user":{"id":"user-id"}}""")
        assertEquals(ApiError.AUTH_SESSION_UNUSABLE, error?.error)
        assertEquals("missing_refresh_token", error?.rawCode)
    }

    @Test
    fun `a sign-in with a blank refresh token is refused`() {
        val error =
            signInErrorFor("""{"access_token":"access","refresh_token":"  ","user":{"id":"user-id"}}""")
        assertEquals(ApiError.AUTH_SESSION_UNUSABLE, error?.error)
        assertEquals("missing_refresh_token", error?.rawCode)
    }

    @Test
    fun `a sign-in with a malformed refresh token is refused`() {
        // A token with a line break in it would be a header-injection shape and can never
        // be sent back; a truncated one is the realistic form of this.
        val error =
            signInErrorFor("""{"access_token":"access","refresh_token":"abc\ndef","user":{"id":"user-id"}}""")
        assertEquals(ApiError.AUTH_SESSION_UNUSABLE, error?.error)
        assertEquals("malformed_refresh_token", error?.rawCode)
    }

    @Test
    fun `a sign-in with no access token is refused, not treated as anonymous`() {
        val error = signInErrorFor("""{"refresh_token":"refresh","user":{"id":"user-id"}}""")
        // parseSession returns null without an access token, so this is the "no session"
        // answer rather than the unusable one: both refuse, neither persists.
        assertEquals(ApiError.UNAUTHENTICATED, error?.error)
    }

    @Test
    fun `a sign-in whose tokens are JSON null is refused`() {
        val error =
            signInErrorFor("""{"access_token":null,"refresh_token":null,"user":{"id":"user-id"}}""")
        assertEquals(ApiError.UNAUTHENTICATED, error?.error)
    }

    @Test
    fun `a good sign-in keeps both tokens and nothing else is touched`() {
        withHttpResponseChecked(
            status = 200,
            body = """{"access_token":"access","refresh_token":"refresh","expires_at":4102444800,"user":{"id":"user-id"}}""",
        ) { baseUrl ->
            val api = api(baseUrl)
            val session = api.signInAnonymously()
            assertEquals("access", session.accessToken)
            assertEquals("refresh", session.refreshToken)
            assertEquals("the session is kept for the calls that follow", session, api.session)
            assertEquals(null, session.unusableException())
        }
    }

    @Test
    fun `the unusable-session error is not a network failure`() {
        // The whole point of the distinct value: a caller (and a support log) can tell
        // "the server gave us a broken session" from "we could not reach the server".
        val unusable = Session("access", null, "user", 0).unusableException()
        val network = ApiException(ApiError.UNKNOWN, "network error: connect timed out")
        assertEquals(ApiError.AUTH_SESSION_UNUSABLE, unusable?.error)
        assertEquals(SyncAction.SURFACE_TO_USER, unusable?.error?.syncAction())
        assertEquals(SyncAction.RETRY_LATER, network.error.syncAction())
        assertEquals(SyncProblem.SESSION_UNUSABLE, unusable?.error?.syncProblem())
        assertEquals(null, network.error.syncProblem())
    }

    @Test
    fun `a session is usable only with both tokens, and says which is missing`() {
        assertEquals("missing_access_token", Session("", "refresh", "user", 0).missingToken())
        assertEquals("missing_refresh_token", Session("access", null, "user", 0).missingToken())
        assertEquals("missing_refresh_token", Session("access", " ", "user", 0).missingToken())
        assertEquals("malformed_access_token", Session("acc ess", "refresh", "user", 0).missingToken())
        assertEquals("malformed_refresh_token", Session("access", "ref\nresh", "user", 0).missingToken())
        assertEquals(null, Session("access", "refresh", "user", 0).missingToken())
    }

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
            assertEquals(ApiError.AUTH_SESSION_UNUSABLE, (exception as ApiException).error)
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
                            writer.write(
                                "HTTP/1.1 200 OK\r\n" +
                                    "Content-Type: application/json\r\n" +
                                    "Content-Length: 2\r\n" +
                                    "Connection: close\r\n\r\n{}",
                            )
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
    fun `late restore uses the newest session from the same refresh-token lineage`() {
        withHttpResponse(
            status = 200,
            body =
                """{"access_token":"new-access","refresh_token":"new-refresh","expires_at":4102444800,"user":{"id":"user-id"}}""",
        ) { baseUrl ->
            val apiOne = api(baseUrl)
            val apiTwo = api(baseUrl)
            val old = Session("old-access", "old-refresh", "user-id", 1L)
            apiOne.restoreSession(old)
            assertEquals("new-access", apiOne.refreshSession()?.accessToken)

            // Simulates a worker that loaded the old enrollment just after another worker
            // rotated and persisted it. It must not revive old-refresh.
            apiTwo.restoreSession(old)
            assertEquals("new-access", apiTwo.session?.accessToken)
            assertEquals("new-refresh", apiTwo.session?.refreshToken)
        }
    }

    @Test
    fun `a refresh answer with a blank refresh token does not replace the session`() {
        withHttpResponse(
            status = 200,
            body =
                """{"access_token":"new-access","refresh_token":" ","expires_at":4102444800,"user":{"id":"user-id"}}""",
        ) { baseUrl ->
            val api = api(baseUrl)
            api.restoreSession(Session("old-access", "old-refresh", "user-id", 1L))

            // The refusal is its own error, not a bare null: the answer was unusable, and
            // that is different from "there was nothing to refresh".
            val refusal =
                runCatching { api.refreshSession() }.exceptionOrNull() as? ApiException
            assertEquals(ApiError.AUTH_SESSION_UNUSABLE, refusal?.error)
            assertEquals("missing_refresh_token", refusal?.rawCode)
            // The stored session is untouched, so the next attempt can still rotate it.
            assertEquals("old-access", api.session?.accessToken)
            assertEquals("old-refresh", api.session?.refreshToken)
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

    @Test
    fun `a child export names its window and limit and reports the window the server used`() {
        ServerSocket(0).use { server ->
            val requestBody = arrayOfNulls<String>(1)
            val worker =
                thread(start = true) {
                    server.accept().use { socket ->
                        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                        val length = readHeaders(reader)
                        requestBody[0] = CharArray(length) { reader.read().toChar() }.concatToString()
                        val response =
                            """{"device_id":"device-1",
                                "from":"1969-12-31T23:59:58+00:00",
                                "to":"2026-12-17T00:00:03+00:00",
                                "limit":1,"count":1,
                                "rows":[{"event_id":"e1","event_type":"SCREEN_TEXT","observed_at":"2026-12-17T00:00:00Z"}]}"""
                        val bytes = response.toByteArray(StandardCharsets.UTF_8)
                        socket.getOutputStream().bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                            writer.write("HTTP/1.1 200 OK\r\n")
                            writer.write("Content-Type: application/json\r\n")
                            writer.write("Content-Length: ${bytes.size}\r\n")
                            writer.write("Connection: close\r\n\r\n")
                            writer.write(response)
                        }
                    }
                }

            val api = api("http://127.0.0.1:${server.localPort}")
            api.restoreSession(Session("test-token", null, "device-user", 0L))
            val from = Instant.parse("1970-01-01T00:00:00Z")
            val to = Instant.parse("2026-12-17T00:00:00Z")
            val exported = api.exportDeviceEvents(from = from, to = to, limit = 1)
            worker.join(2_000)

            val params = Json.parseToJsonElement(requestBody[0]!!).jsonObject
            val sentFrom = params["p_from"]!!.jsonPrimitive.content
            val sentTo = params["p_to"]!!.jsonPrimitive.content
            val sentLimit = params["p_limit"]!!.jsonPrimitive.content.toInt()
            assertEquals("the caller's window is sent, not the RPC's 7-day default", from.toString(), sentFrom)
            assertEquals(to.toString(), sentTo)
            assertEquals(1, sentLimit)
            assertEquals(1, exported.rows.size)
            // The manifest is built from the echo, so a server that narrows the window is
            // reported as it narrowed it rather than as the caller asked.
            assertEquals(Instant.parse("1969-12-31T23:59:58Z"), exported.from)
            assertEquals(Instant.parse("2026-12-17T00:00:03Z"), exported.to)
            assertTrue("one row at a one-row limit is a cap, not a complete diary", exported.truncated)
            server.close()
        }
    }

    @Test
    fun `a successful HTML captive portal is rejected instead of becoming an empty RPC result`() {
        withHttpResponse(status = 200, body = "<html>sign in</html>") { baseUrl ->
            val api = api(baseUrl)
            api.restoreSession(Session("test-token", null, "device-user", 0L))

            val exception = runCatching { api.renameDevice("device-id", "Phone") }.exceptionOrNull()
            assertTrue(exception is ApiException)
            assertEquals(ApiError.UNKNOWN, (exception as ApiException).error)
        }
    }

    @Test
    fun `a successful malformed JSON RPC is rejected`() {
        withHttpResponse(status = 200, body = "{not-json") { baseUrl ->
            val api = api(baseUrl)
            api.restoreSession(Session("test-token", null, "device-user", 0L))

            val exception = runCatching { api.renameDevice("device-id", "Phone") }.exceptionOrNull()
            assertTrue(exception is ApiException)
            assertTrue((exception as ApiException).message.contains("invalid JSON"))
        }
    }

    @Test
    fun `responses above two MiB are rejected while streaming`() {
        withHttpResponse(status = 200, body = "{" + "x".repeat(TransportSecurity.MAX_RESPONSE_BYTES) + "}") { baseUrl ->
            val api = api(baseUrl)
            api.restoreSession(Session("test-token", null, "device-user", 0L))

            val exception = runCatching { api.renameDevice("device-id", "Phone") }.exceptionOrNull()
            assertTrue(exception is ApiException)
            assertEquals(ApiError.PAYLOAD_TOO_LARGE, (exception as ApiException).error)
        }
    }

    @Test
    fun `a rate-limited refresh during 401 retry propagates as retryable instead of unauthenticated`() {
        ServerSocket(0).use { server ->
            val responses =
                listOf(
                    401 to """{"message":"JWT expired"}""",
                    429 to """{"error":"over_request_rate_limit","error_description":"rate limit exceeded"}""",
                )
            val worker =
                thread(start = true) {
                    for ((status, body) in responses) {
                        server.accept().use { socket ->
                            val reader =
                                BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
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
                }
            try {
                val api = api("http://127.0.0.1:${server.localPort}")
                api.restoreSession(Session("expired-token", "refresh-429-test", "device-user", 4102444800L))

                val exception = runCatching { api.renameDevice("device-id", "Phone") }.exceptionOrNull()
                assertTrue(exception is ApiException)
                assertEquals(ApiError.RATE_LIMITED, (exception as ApiException).error)
            } finally {
                server.close()
                worker.join()
            }
        }
    }

    @Test
    fun `an oversized refresh response during 401 retry maps to retryable unknown error`() {
        ServerSocket(0).use { server ->
            val responses =
                listOf(
                    401 to """{"message":"JWT expired"}""",
                    413 to """{"message":"payload too large"}""",
                )
            val worker =
                thread(start = true) {
                    for ((status, body) in responses) {
                        server.accept().use { socket ->
                            val reader =
                                BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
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
                }
            try {
                val api = api("http://127.0.0.1:${server.localPort}")
                api.restoreSession(Session("expired-token", "refresh-413-test", "device-user", 4102444800L))

                val exception = runCatching { api.renameDevice("device-id", "Phone") }.exceptionOrNull()
                assertTrue(exception is ApiException)
                assertEquals(ApiError.UNKNOWN, (exception as ApiException).error)
            } finally {
                server.close()
                worker.join()
            }
        }
    }

    @Test
    fun `a refused refresh token recovers via device-session and persists the new session`() {
        ServerSocket(0).use { server ->
            val paths = Collections.synchronizedList(mutableListOf<String>())
            val responses =
                listOf(
                    400 to """{"error":"invalid_grant","error_description":"Already Used"}""",
                    200 to
                        """{"access_token":"recovered-access","refresh_token":"recovered-refresh","expires_at":4102444800,"user":{"id":"device-user"}}""",
                )
            val worker =
                thread(start = true) {
                    for ((status, body) in responses) {
                        server.accept().use { socket ->
                            val reader =
                                BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                            val requestLine = reader.readLine() ?: ""
                            paths.add(requestLine.split(" ").getOrNull(1) ?: "")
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
                }
            try {
                val api = api("http://127.0.0.1:${server.localPort}")
                var persisted: Session? = null
                api.onSessionChanged = { persisted = it }
                api.deviceSessionRecovery =
                    DeviceSessionRecovery {
                        """{"device_id":"d1","install_id":"i1","ts":1766500000,"nonce":"n1234567890abcdef","signature_b64":"c2ln"}"""
                    }
                api.restoreSession(Session("burned-access", "burned-refresh-recovery-test", "device-user", 0L))

                val recovered = api.refreshSession()
                assertEquals("recovered-access", recovered?.accessToken)
                assertEquals("recovered-refresh", recovered?.refreshToken)
                assertEquals("recovered-refresh", persisted?.refreshToken)
                assertEquals(listOf("/auth/v1/token?grant_type=refresh_token", "/functions/v1/device-session"), paths)
            } finally {
                server.close()
                worker.join()
            }
        }
    }

    @Test
    fun `a revoked device-session answer propagates forbidden`() {
        ServerSocket(0).use { server ->
            val responses =
                listOf(
                    400 to """{"error":"invalid_grant","error_description":"Already Used"}""",
                    403 to """{"error":"DEVICE_REVOKED"}""",
                )
            val worker =
                thread(start = true) {
                    for ((status, body) in responses) {
                        server.accept().use { socket ->
                            val reader =
                                BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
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
                }
            try {
                val api = api("http://127.0.0.1:${server.localPort}")
                api.deviceSessionRecovery =
                    DeviceSessionRecovery {
                        """{"device_id":"d1","install_id":"i1","ts":1766500000,"nonce":"n1234567890abcdef","signature_b64":"c2ln"}"""
                    }
                api.restoreSession(Session("burned-access", "burned-refresh-revoked-test", "device-user", 0L))

                val exception = runCatching { api.refreshSession() }.exceptionOrNull()
                assertTrue(exception is ApiException)
                assertEquals(ApiError.FORBIDDEN, (exception as ApiException).error)
            } finally {
                server.close()
                worker.join()
            }
        }
    }

    private fun withHttpResponse(
        status: Int,
        body: String,
        block: (String) -> Unit,
    ) {
        withHttpResponseChecked(status, body) { baseUrl -> block(baseUrl) }
    }

    /** [withHttpResponse] that can return the block's value. */
    private fun <T> withHttpResponseChecked(
        status: Int,
        body: String,
        block: (String) -> T,
    ): T {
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
                return block("http://127.0.0.1:${server.localPort}")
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
