package com.jeffers.phonediary.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import kotlin.concurrent.thread

/**
 * The device side of existing-device recovery, against a real socket.
 *
 * The consume RPC is the one call that spends a parent's code, so three things are pinned
 * here rather than in a screen: what the phone sends (the code and its own unchanged
 * install id, nothing privileged), what it makes of the server's refusal envelope (each
 * `reason` token maps to its own typed refusal), and that a refusal is never read as a
 * success. The contract is docs/specs/device-recovery-rpc-contract.md §3.
 *
 * The server is a one-shot [ServerSocket] that records the request body, the same idiom
 * [PhoneDiaryApiTest] uses for the transport.
 */
class RecoveryAttemptTest {
    private fun api(baseUrl: String): PhoneDiaryApi =
        PhoneDiaryApi(baseUrl, "test-key", allowCleartext = true).apply {
            restoreSession(Session("device-token", "device-refresh", "device-user", 4_102_444_800L))
        }

    /** Serves one request with [body], returning the request body the phone sent. */
    private fun withServer(
        status: Int,
        body: String,
        block: (PhoneDiaryApi) -> Unit,
    ): String {
        ServerSocket(0).use { server ->
            val request = arrayOfNulls<String>(1)
            val worker =
                thread(start = true) {
                    server.accept().use { socket ->
                        val reader =
                            BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                        val length = readHeaders(reader)
                        request[0] = CharArray(length) { reader.read().toChar() }.concatToString()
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
                block(api("http://127.0.0.1:${server.localPort}"))
            } finally {
                server.close()
                worker.join(2_000)
            }
            return request[0].orEmpty()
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

    private fun consume(api: PhoneDiaryApi): RecoveryOutcome =
        api.consumeDeviceRecovery(
            code = "ABCD2345",
            nickname = "Freya phone",
            publicKeyPem = "-----BEGIN PUBLIC KEY-----\nkey\n-----END PUBLIC KEY-----",
            keyFingerprint = "aa:bb:cc:dd:ee:ff:00:11",
            installId = "install-id-1234",
        )

    @Test
    fun `the phone sends the code and its own install id, and reads the binding back`() {
        val sent =
            withServer(
                status = 200,
                body =
                    """{"ok":true,"recovered":true,"device_id":"device-1",
                    "family_id":"family-1","family_name":"Jeffers Household",
                    "enrollment_state":"active","policy_state":"active","policy_revision":2,
                    "recovery_id":"recovery-1"}""",
            ) { api ->
                val outcome = consume(api)
                assertTrue("the server accepted it: $outcome", outcome is RecoveryOutcome.Recovered)
                val binding = (outcome as RecoveryOutcome.Recovered).binding
                assertEquals("device-1", binding.deviceId)
                assertEquals("family-1", binding.familyId)
                assertEquals("Jeffers Household", binding.familyName)
                assertEquals(2, binding.policyRevision)
            }

        val params = Json.parseToJsonElement(sent).jsonObject
        assertEquals("ABCD2345", params["p_code"]?.jsonPrimitive?.content)
        assertEquals("install-id-1234", params["p_install_id"]?.jsonPrimitive?.content)
        assertEquals("Freya phone", params["p_nickname"]?.jsonPrimitive?.content)
        assertTrue(
            "the key travels so the server can bind it",
            params["p_public_key_pem"]?.jsonPrimitive?.content?.startsWith("-----BEGIN PUBLIC KEY-----") ==
                true,
        )
        assertEquals("aa:bb:cc:dd:ee:ff:00:11", params["p_key_fingerprint"]?.jsonPrimitive?.content)
        assertFalse(
            "no privileged material may be sent: $sent",
            sent.contains("service_role") || sent.contains("parent"),
        )
    }

    /**
     * Every refusal token the contract names, plus the shape they are read from: the
     * server's lowercase `reason` and its uppercase `code` must land on the same value.
     */
    @Test
    fun `every server refusal maps to its own typed refusal`() {
        val cases =
            mapOf(
                "expired" to RecoveryRefusal.EXPIRED,
                "revoked" to RecoveryRefusal.REVOKED_OR_SUPERSEDED,
                "superseded" to RecoveryRefusal.REVOKED_OR_SUPERSEDED,
                "consumed" to RecoveryRefusal.CONSUMED,
                "device_missing" to RecoveryRefusal.DEVICE_MISSING,
                "install_id_missing" to RecoveryRefusal.INSTALL_ID_MISMATCH,
                "install_id_mismatch" to RecoveryRefusal.INSTALL_ID_MISMATCH,
                "cross_family_install_id" to RecoveryRefusal.INSTALL_ID_NOT_THIS_DEVICE,
                "ambiguous_install_id" to RecoveryRefusal.INSTALL_ID_NOT_THIS_DEVICE,
                "key_conflict" to RecoveryRefusal.KEY_CONFLICT,
                "caller_already_bound" to RecoveryRefusal.CALLER_ALREADY_BOUND,
                "invalid_request" to RecoveryRefusal.INVALID_REQUEST,
                "validation_failed" to RecoveryRefusal.INVALID_REQUEST,
            )
        for ((reason, expected) in cases) {
            withServer(
                status = 200,
                body = """{"ok":false,"code":"${reason.uppercase()}","reason":"$reason"}""",
            ) { api ->
                val outcome = consume(api)
                assertTrue("a refusal must not be read as success: $outcome", outcome is RecoveryOutcome.Refused)
                assertEquals("for reason $reason", expected, (outcome as RecoveryOutcome.Refused).refusal)
            }
        }
    }

    @Test
    fun `an unknown code is its own refusal`() {
        withServer(
            status = 200,
            body = """{"ok":false,"code":"UNKNOWN_CODE","reason":"that code was never issued"}""",
        ) { api ->
            val outcome = consume(api)
            assertTrue("a refusal must not be read as success: $outcome", outcome is RecoveryOutcome.Refused)
            assertEquals(
                RecoveryRefusal.UNKNOWN_CODE,
                (outcome as RecoveryOutcome.Refused).refusal,
            )
        }
    }

    @Test
    fun `an envelope with neither a binding nor a known code is still a refusal, not a success`() {
        withServer(status = 200, body = """{"ok":false,"code":"SOMETHING_NEW","reason":"new"}""") { api ->
            val outcome = consume(api)
            assertEquals(RecoveryRefusal.OTHER, (outcome as RecoveryOutcome.Refused).refusal)
        }
    }
}
