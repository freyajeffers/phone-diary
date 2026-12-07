package com.jeffers.phonediary.data

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.util.Base64

/**
 * The two calls a pairing phone makes to the portal, against a real HTTP server.
 *
 * A fake `HttpURLConnection` would only prove that the fake works; these assertions are
 * about what leaves the phone — the path, the JSON body, and the fact that a refusal is a
 * `null` rather than an exception a pairing screen would have to catch.
 */
class AttestationClientTest {
    private lateinit var server: HttpServer
    private lateinit var baseUrl: String

    private var requestedPath: String? = null
    private var requestedBody: String? = null
    private var requestedContentType: String? = null
    private var status = 200
    private var response = "{}"

    @Before
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange: HttpExchange ->
            requestedPath = exchange.requestURI.path
            requestedContentType = exchange.requestHeaders.getFirst("Content-Type")
            requestedBody = exchange.requestBody.bufferedReader().use { it.readText() }
            val bytes = response.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}/"
    }

    @After
    fun stop() {
        server.stop(0)
    }

    @Test
    fun `a challenge is fetched as JSON and decoded to 32 bytes`() {
        val challenge = ByteArray(32) { (it * 3).toByte() }
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(challenge)
        response = """{"challenge":"$encoded","challenge_token":"token-1","expires_at":"2026-12-07T10:10:00Z"}"""

        val issued = AttestationClient(baseUrl).challenge()

        assertEquals("/attest/challenge", requestedPath)
        assertEquals("application/json", requestedContentType)
        assertEquals("token-1", issued?.token)
        assertEquals("2026-12-07T10:10:00Z", issued?.expiresAt)
        assertTrue(challenge.contentEquals(issued?.bytes()))
    }

    @Test
    fun `the verdict request carries the challenge token, the chain and the app version`() {
        response = """{"token":"verdict-1","security_level":"strongbox"}"""
        val chain = listOf("-----BEGIN CERTIFICATE-----\nleaf\n-----END CERTIFICATE-----\n")

        val token = AttestationClient(baseUrl).verify("token-1", chain, "0.28.0")

        assertEquals("verdict-1", token)
        assertEquals("/attest", requestedPath)
        val body = requestedBody ?: error("no body")
        assertTrue(body.contains("token-1"))
        assertTrue(body.contains("0.28.0"))
        assertTrue(body.contains("BEGIN CERTIFICATE"))
    }

    @Test
    fun `a refused chain is no token, not an exception`() {
        status = 422
        response = """{"error":"attestation_rejected","reasons":["challenge_mismatch"]}"""

        assertNull(AttestationClient(baseUrl).verify("token-1", listOf("pem"), "0.28.0"))
    }

    @Test
    fun `a portal that is not configured is not asked`() {
        assertNull(AttestationClient("").challenge())
        assertNull("a blank base URL makes no request at all", requestedPath)
    }

    @Test
    fun `an unreachable portal is a null, not a thrown pairing failure`() {
        // Port 1 on loopback refuses the connection immediately.
        assertNull(AttestationClient("http://127.0.0.1:1").challenge())
    }
}
