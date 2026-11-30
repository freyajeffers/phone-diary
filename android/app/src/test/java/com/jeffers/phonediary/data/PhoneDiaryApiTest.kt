package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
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
