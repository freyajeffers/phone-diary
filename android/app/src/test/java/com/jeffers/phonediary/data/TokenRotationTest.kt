package com.jeffers.phonediary.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * KB-S0-4A3 / t_cf02a60f: a rotation is one atomic unit, and it happens before expiry.
 *
 * The card's five acceptance criteria, each as a deterministic JVM test:
 *
 *  1. a token inside the lead window triggers exactly ONE refresh, and concurrent
 *     requests share it (GoTrue rotates a refresh token once; a second request with the
 *     same one is reuse detection and revokes the family);
 *  2. the rotation persists BOTH tokens together, through the DeviceStore's own atomic
 *     write, never one without the other;
 *  3. a crash between fetch and persist leaves the previous session loadable and valid;
 *  4. the 401 → refresh → retry path still recovers;
 *  5. a refused refresh raises the distinct error instead of clearing or downgrading the
 *     session.
 *
 * The auth endpoint is this test's own loopback server, so the rotation is real HTTP
 * against real code. The Keystore is stood in for as in [DeviceStoreTokensTest]
 * (`label|plaintext` base64), so the sealing is the real code too.
 */
@RunWith(RobolectricTestRunner::class)
class TokenRotationTest {
    private lateinit var context: Context
    private lateinit var file: File
    private lateinit var server: ServerSocket
    private val requests = AtomicInteger()

    /** Paths this server was asked for, in order, so a test can prove what was and was not sent. */
    private val paths = ConcurrentLinkedQueue<String>()

    private val wrap: (ByteArray, String) -> String = { bytes, aad ->
        java.util.Base64
            .getEncoder()
            .encodeToString("$aad|".toByteArray() + bytes)
    }
    private val unwrap: (String, String) -> ByteArray = { stored, aad ->
        val raw =
            java.util.Base64
                .getDecoder()
                .decode(stored)
        val prefix = "$aad|".toByteArray()
        require(raw.size > prefix.size && raw.copyOfRange(0, prefix.size).contentEquals(prefix)) {
            "ciphertext was written for a different slot"
        }
        raw.copyOfRange(prefix.size, raw.size)
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        file = File(context.noBackupFilesDir, "device.json")
        listOf("", ".bak", ".recovery").forEach { suffix ->
            File(context.noBackupFilesDir, "device.json$suffix").delete()
        }
        server = ServerSocket(0)
        requests.set(0)
        paths.clear()
    }

    @After
    fun tearDown() {
        runCatching { server.close() }
    }

    private fun store() = DeviceStore(context, wrapSecret = wrap, unwrapSecret = unwrap, keystoreAvailable = { true })

    private fun enrollment(
        access: String = "access-1",
        refresh: String? = "refresh-1",
        expiresAt: Long = 0,
    ) = Enrollment(
        deviceId = "device-1",
        familyId = "family-1",
        keyFingerprint = "fingerprint",
        publicKeyPem = "public-key",
        wrappedPrivateKey = "wrapped-key",
        accessToken = access,
        refreshToken = refresh,
        expiresAtEpochSeconds = expiresAt,
    )

    private fun api(baseUrl: String = "http://127.0.0.1:${server.localPort}") = PhoneDiaryApi(baseUrl, "test-key", allowCleartext = true)

    // ------------------------------------------------------------ the loopback server

    /**
     * Serves [count] connections, answering each with [respond] (status, body) after
     * recording its request line. Returns a handle whose [stop] closes the loop, so a
     * test can assert on what arrived while the socket is still open.
     */
    private inner class Responder(
        private val count: Int,
        private val respond: (path: String, index: Int) -> Pair<Int, String>,
    ) {
        private val ready = CountDownLatch(Math.max(count, 1))
        private val handled = AtomicInteger()
        private val closed = CountDownLatch(1)

        init {
            thread(start = true) {
                try {
                    while (!server.isClosed && handled.get() < count) {
                        val socket = server.accept()
                        thread(start = true) {
                            socket.use { accepted ->
                                val reader =
                                    BufferedReader(
                                        InputStreamReader(accepted.getInputStream(), StandardCharsets.UTF_8),
                                    )
                                val requestLine = reader.readLine().orEmpty()
                                val path = requestLine.split(' ').getOrElse(1) { "" }
                                val contentLength = readHeaders(reader)
                                repeat(contentLength) { reader.read() }
                                val index = handled.getAndIncrement()
                                requests.incrementAndGet()
                                paths += path
                                ready.countDown()
                                val (status, body) = respond(path, index)
                                val bytes = body.toByteArray(StandardCharsets.UTF_8)
                                accepted.getOutputStream().bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                                    writer.write("HTTP/1.1 $status Answer\r\n")
                                    writer.write("Content-Type: application/json\r\n")
                                    writer.write("Content-Length: ${bytes.size}\r\n")
                                    writer.write("Connection: close\r\n")
                                    writer.write("\r\n")
                                    writer.write(body)
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                    // Closing the server socket ends the accept loop after the test.
                } finally {
                    closed.countDown()
                }
            }
        }

        /** Waits until the first request arrived (or the timeout). */
        fun awaitFirst(): Boolean = ready.await(5, TimeUnit.SECONDS)

        fun stop() {
            runCatching { server.close() }
            closed.await(5, TimeUnit.SECONDS)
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

    private fun sessionJson(
        access: String,
        refresh: String,
        expiresAt: Long,
    ): String = """{"access_token":"$access","refresh_token":"$refresh","expires_at":$expiresAt,"user":{"id":"user-id"}}"""

    // ------------------------------------------------- (1) near expiry: exactly one refresh

    @Test
    fun `a token near expiry is refreshed once before the request`() {
        val renewAt = 4_000_000_000L
        val responder =
            Responder(2) { path, _ ->
                if (path.contains("grant_type=refresh_token")) {
                    200 to sessionJson("rotated-access", "rotated-refresh", renewAt)
                } else {
                    200 to """{"ok":true}"""
                }
            }
        val api = api()
        // One second left: inside the lead window.
        api.restoreSession(Session("old-access", "old-refresh", "user-id", nowSeconds() + 1))
        api.rpc("rpc_fetch_policy_v1", kotlinx.serialization.json.JsonObject(emptyMap()))

        assertTrue(responder.awaitFirst())
        responder.stop()

        assertEquals("exactly one rotation, then the request", 2, requests.get())
        val seen = paths.toList()
        assertTrue(seen[0], seen[0].contains("grant_type=refresh_token"))
        assertEquals("/rest/v1/rpc/rpc_fetch_policy_v1", seen[1])
        assertEquals("the rotated token is what the request used", "rotated-access", api.session?.accessToken)
    }

    @Test
    fun `a token far from expiry is not refreshed`() {
        val responder = Responder(1) { _, _ -> 200 to """{"ok":true}""" }
        val api = api()
        api.restoreSession(Session("old-access", "old-refresh", "user-id", nowSeconds() + 3 * 60 * 60))
        api.rpc("rpc_fetch_policy_v1", kotlinx.serialization.json.JsonObject(emptyMap()))

        assertTrue(responder.awaitFirst())
        responder.stop()

        assertEquals("no rotation for a healthy token", 1, requests.get())
        assertFalse(paths.any { it.contains("grant_type=refresh_token") })
    }

    @Test
    fun `concurrent near-expiry requests share one refresh`() {
        val renewAt = 4_000_000_000L
        val responder =
            Responder(5) { path, _ ->
                if (path.contains("grant_type=refresh_token")) {
                    // Hold the answer so every other caller is inside the flight when it lands.
                    Thread.sleep(300)
                    200 to sessionJson("rotated-access", "rotated-refresh", renewAt)
                } else {
                    200 to """{"ok":true}"""
                }
            }
        val nearExpiry = Session("old-access", "old-refresh", "user-id", nowSeconds() + 5)
        val first = api().also { it.restoreSession(nearExpiry) }
        val second = api().also { it.restoreSession(nearExpiry) }
        val failures = ConcurrentLinkedQueue<Throwable>()
        val workers =
            listOf(first, second).map { api ->
                thread(start = true) {
                    runCatching { api.rpc("rpc_fetch_policy_v1", kotlinx.serialization.json.JsonObject(emptyMap())) }
                        .onFailure { failures += it }
                }
            }
        workers.forEach { it.join(10_000) }
        responder.stop()

        assertTrue("no caller may fail: $failures", failures.isEmpty())
        assertEquals(
            "one rotation for the whole process, never one per caller",
            1,
            paths.count { it.contains("grant_type=refresh_token") },
        )
    }

    // -------------------------------------- (2) rotation persists both tokens atomically

    @Test
    fun `a rotation persists the access and refresh tokens together`() {
        val store = store()
        store.savePaired(enrollment("old-access", "old-refresh", expiresAt = nowSeconds() + 60))
        val renewAt = nowSeconds() + 3_600

        val responder = Responder(1) { _, _ -> 200 to sessionJson("rotated-access", "rotated-refresh", renewAt) }
        val api = api()
        api.restoreSession(store.load()!!.toSession())
        api.persistSessionTo(store)
        api.refreshSession()
        responder.stop()

        val stored = store.load()!!
        // Never one without the other: the pair on disk is one complete answer, written by
        // one updateSession (one locked read-modify-write over an atomically renamed file).
        assertEquals("rotated-access" to "rotated-refresh", stored.accessToken to stored.refreshToken)
        assertEquals(renewAt, stored.expiresAtEpochSeconds)
        assertEquals(null, stored.toSession().unusableException())
    }

    @Test
    fun `an update with the same expiry second but a new pair is not dropped`() {
        // A refresh inside the token's last hour can land in the same second as the old
        // expiry. Refusing it because `expiresAt` did not grow would keep the spent token.
        val store = store()
        store.savePaired(enrollment("old-access", "old-refresh", expiresAt = 5_000))

        store.updateSession(accessToken = "rotated-access", refreshToken = "rotated-refresh", expiresAt = 5_000)

        assertEquals("rotated-access", store.load()!!.accessToken)
        assertEquals("rotated-refresh", store.load()!!.refreshToken)
    }

    // -------------------------------- (3) a crash mid-rotation leaves the old session valid

    @Test
    fun `a crash between fetch and persist leaves the previous session loadable and valid`() {
        val store = store()
        store.savePaired(enrollment("old-access", "old-refresh", expiresAt = nowSeconds() + 90))
        // What a process killed inside the write leaves: the rotation is fetched and
        // adopted in memory, then the persistence call fails before anything lands. A
        // Keystore that refuses to wrap produces exactly that from the store's side.
        val dyingStore =
            DeviceStore(
                context,
                wrapSecret = { _, _ -> error("process died before the write") },
                unwrapSecret = unwrap,
                keystoreAvailable = { true },
            )

        val responder = Responder(1) { _, _ -> 200 to sessionJson("rotated-access", "rotated-refresh", nowSeconds() + 3_600) }
        val api = api()
        api.restoreSession(store.load()!!.toSession())
        api.persistSessionTo(dyingStore)
        val failure = runCatching { api.refreshSession() }.exceptionOrNull()
        responder.stop()

        assertNotNull("the fetch did happen", failure)
        // A new store instance is what a restarted process sees: nothing from memory.
        val restarted = store().load()!!
        assertEquals("old-access", restarted.accessToken)
        assertEquals("old-refresh", restarted.refreshToken)
        assertEquals(
            "the previous session is still renewable",
            null,
            restarted.toSession().unusableException(),
        )
    }

    @Test
    fun `a refused rotation writes nothing over the stored session`() {
        val store = store()
        store.savePaired(enrollment("old-access", "old-refresh", expiresAt = nowSeconds() + 60))
        // Every read may migrate the record, and a read inside the lock mirrors the newest
        // copy back; those writes are not the rotation's. Take the baseline after them.
        val api = api()
        api.restoreSession(store.load()!!.toSession())
        api.persistSessionTo(store)
        store.load()
        val before = file.readText()

        val responder = Responder(1) { _, _ -> 400 to """{"error":"invalid_grant","error_description":"Invalid Refresh Token"}""" }
        runCatching { api.refreshSession() }
        responder.stop()

        assertEquals("the stored document must be untouched", before, file.readText())
        assertEquals("and still be the old, renewable pair", "old-refresh", store.load()!!.refreshToken)
    }

    // ------------------------------------------------ (4) the 401 retry path still recovers

    @Test
    fun `a 401 on the request refreshes once and retries`() {
        val renewAt = nowSeconds() + 3_600
        val responder =
            Responder(3) { path, index ->
                when {
                    path.contains("grant_type=refresh_token") -> 200 to sessionJson("rotated-access", "rotated-refresh", renewAt)
                    index == 0 -> 401 to """{"code":"PT401","message":"expired"}"""
                    else -> 200 to """{"ok":true}"""
                }
            }
        val api = api()
        // Not near expiry: the proactive path stays out of the way, so this is the 401 path.
        api.restoreSession(Session("old-access", "old-refresh", "user-id", nowSeconds() + 3_600))
        val result = api.rpc("rpc_fetch_policy_v1", kotlinx.serialization.json.JsonObject(emptyMap()))
        responder.stop()

        assertTrue(result.containsKey("ok"))
        assertEquals("request, rotation, retry", 3, requests.get())
        val seen = paths.toList()
        assertEquals("/rest/v1/rpc/rpc_fetch_policy_v1", seen[0])
        assertTrue(seen[1], seen[1].contains("grant_type=refresh_token"))
        assertEquals("/rest/v1/rpc/rpc_fetch_policy_v1", seen[2])
    }

    @Test
    fun `a 401 whose refresh is refused keeps the original 401 and the session`() {
        val responder =
            Responder(2) { path, _ ->
                if (path.contains("grant_type=refresh_token")) {
                    400 to """{"error":"invalid_grant"}"""
                } else {
                    401 to """{"code":"PT401","message":"expired"}"""
                }
            }
        val api = api()
        api.restoreSession(Session("old-access", "old-refresh", "user-id", nowSeconds() + 3_600))
        val thrown =
            assertThrows(ApiException::class.java) {
                api.rpc("rpc_fetch_policy_v1", kotlinx.serialization.json.JsonObject(emptyMap()))
            }
        responder.stop()

        assertEquals("the original refusal stands", ApiError.UNAUTHENTICATED, thrown.error)
        assertEquals("and the session is neither cleared nor downgraded", "old-refresh", api.session?.refreshToken)
    }

    // ----------------------------------- (5) a failed refresh surfaces the distinct error

    @Test
    fun `a refused refresh raises its own error, not a generic one`() {
        val responder = Responder(1) { _, _ -> 400 to """{"error":"invalid_grant"}""" }
        val api = api()
        api.restoreSession(Session("old-access", "old-refresh", "user-id", nowSeconds() + 3_600))
        val thrown =
            assertThrows(ApiException::class.java) {
                api.refreshSession()
            }
        responder.stop()

        assertEquals(ApiError.AUTH_REFRESH_FAILED, thrown.error)
        assertEquals(SyncAction.RE_AUTHENTICATE, thrown.error.syncAction())
        assertEquals(SyncProblem.REAUTH_REQUIRED, thrown.error.syncProblem())
        // Distinct from a network failure, which retries, and from a plain 401.
        assertEquals(SyncAction.RETRY_LATER, ApiError.UNKNOWN.syncAction())
        assertNull(ApiError.UNKNOWN.syncProblem())
        assertEquals(SyncAction.RE_AUTHENTICATE, ApiError.UNAUTHENTICATED.syncAction())
        // The session survives the refusal: re-pairing is the fix, not losing what is stored.
        assertEquals("old-refresh", api.session?.refreshToken)
    }

    @Test
    fun `a refresh answer with no session raises its own error`() {
        val responder = Responder(1) { _, _ -> 200 to """{"expires_at":4102444800}""" }
        val api = api()
        api.restoreSession(Session("old-access", "old-refresh", "user-id", nowSeconds() + 3_600))
        val thrown =
            assertThrows(ApiException::class.java) {
                api.refreshSession()
            }
        responder.stop()

        assertEquals(ApiError.AUTH_SESSION_INVALID, thrown.error)
        assertEquals("old-refresh", api.session?.refreshToken)
    }

    @Test
    fun `a network failure stays a retryable error, not a sign-in refusal`() {
        // No server is listening: the port is closed by [tearDown]'s socket being unused.
        val dead = ServerSocket(0).use { it.localPort }
        val api = PhoneDiaryApi("http://127.0.0.1:$dead", "test-key", allowCleartext = true)
        api.restoreSession(Session("old-access", "old-refresh", "user-id", nowSeconds() + 3_600))

        val thrown = assertThrows(ApiException::class.java) { api.refreshSession() }

        assertEquals(ApiError.UNKNOWN, thrown.error)
        assertEquals(SyncAction.RETRY_LATER, thrown.error.syncAction())
        assertEquals("old-refresh", api.session?.refreshToken)
    }

    // ------------------------------------------ rotation semantics: one rotation per token

    @Test
    fun `a rotated-away refresh token is never presented a second time`() {
        val renewAt = nowSeconds() + 3_600
        val responder =
            Responder(2) { path, _ ->
                if (path.contains("grant_type=refresh_token")) {
                    200 to sessionJson("rotated-access", "rotated-refresh", renewAt)
                } else {
                    200 to """{"ok":true}"""
                }
            }
        val apiOne = api()
        apiOne.restoreSession(Session("old-access", "old-refresh", "user-id", nowSeconds() + 3_600))
        assertEquals("rotated-access", apiOne.refreshSession()?.accessToken)

        // A second instance restores the OLD enrollment after the rotation (a worker that
        // read the file before the write landed). Presenting old-refresh again would be
        // reuse detection; it must take the successor instead.
        val apiTwo = api()
        apiTwo.restoreSession(Session("old-access", "old-refresh", "user-id", nowSeconds() + 3_600))
        assertEquals("rotated-refresh", apiTwo.session?.refreshToken)

        // And refreshing from there rotates the successor's lineage, never the spent token:
        // one request, carrying rotated-refresh.
        assertEquals("rotated-access", apiTwo.refreshSession()?.accessToken)
        responder.stop()
        assertEquals("one rotation per refresh token", 2, paths.count { it.contains("grant_type=refresh_token") })
    }

    private fun nowSeconds(): Long = System.currentTimeMillis() / 1_000L
}
