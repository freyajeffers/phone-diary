package com.jeffers.phonediary.data

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * The rules every outbound request has to satisfy (R10-NET-01).
 *
 * Kept apart from the client so they can be exercised without a socket: whether a URL is
 * acceptable, whether a body is too large, and whether a `200 OK` is actually an answer are
 * decisions a phone makes on every sync, and each of them has been got wrong somewhere.
 */
object TransportSecurity {
    /** 2 MiB. Every response this app reads is a policy, a page of events or an error. */
    const val MAX_RESPONSE_BYTES: Int = 2 * 1024 * 1024

    /** Hosts a debug build may talk to over plain HTTP, and only those. */
    val CLEARTEXT_HOSTS: Set<String> = setOf("10.0.2.2", "127.0.0.1", "localhost", "::1", "192.168.240.1")

    /**
     * Why [baseUrl] may not be used, or null when it may.
     *
     * A cleartext URL is allowed only when the caller says this is a development build *and*
     * the host is a loopback or the emulator's host alias. A release build with an `http://`
     * backend is a diary in the clear, and the answer is to refuse every request rather than
     * to send one and hope.
     */
    fun refuseReason(
        baseUrl: String,
        allowCleartext: Boolean,
    ): String? {
        val trimmed = baseUrl.trim()
        if (trimmed.isEmpty()) return "no backend is configured"
        val scheme = trimmed.substringBefore("://", "").lowercase()
        if (scheme == "https") return null
        if (scheme != "http") return "unsupported scheme in backend URL"
        if (!allowCleartext) return "refusing a plaintext backend in this build"
        val host = hostOf(trimmed)
        return if (host != null && host in CLEARTEXT_HOSTS) null else "refusing plaintext to $host"
    }

    fun hostOf(url: String): String? {
        val rest = url.substringAfter("://", "")
        if (rest.isEmpty()) return null
        val authority = rest.substringBefore('/').substringBefore('?')
        if (authority.startsWith("[")) return authority.substringAfter('[').substringBefore(']')
        return authority.substringBefore(':').ifBlank { null }
    }

    /** A declared length is refused before a single byte is read. */
    fun lengthAcceptable(declared: Long): Boolean = declared in 0..MAX_RESPONSE_BYTES.toLong()

    /**
     * The read cap, applied while reading rather than after: a hostile server that never ends
     * its body is the case a length check does not cover.
     */
    fun exceedsCap(readSoFar: Int): Boolean = readSoFar > MAX_RESPONSE_BYTES

    /**
     * Whether this `200 OK` is an answer at all.
     *
     * A captive portal, a proxy error page and a CDN's HTML welcome all arrive as `200` with
     * `text/html`. Parsing one as JSON used to throw inside a `runCatching` that returned
     * `{}` — a silent, empty success on every endpoint that asked for an object.
     */
    fun looksLikeJson(
        contentType: String?,
        body: String,
    ): Boolean {
        if (body.isBlank()) return true
        val type = contentType?.lowercase().orEmpty()
        if (type.isNotEmpty() && "json" !in type) return false
        val first = body.trimStart().firstOrNull() ?: return true
        return first == '{' ||
            first == '[' ||
            first == '"' ||
            first.isDigit() ||
            first == '-' ||
            first == 't' ||
            first == 'f' ||
            first == 'n'
    }
}

/**
 * Reads a response body under the rules above, or throws [ApiException].
 *
 * Kept here rather than inside the client because four separate refusals happen at this one
 * seam — a redirect, a declared length past the cap, a streamed body past the cap, and a `200`
 * whose body is not JSON — and a client that mixed them with its own control flow was one
 * `throwsCount` over budget and, worse, easy to read as four unrelated conditions.
 */
internal fun readResponseBody(
    status: Int,
    declaredLength: Long,
    contentType: String?,
    stream: java.io.InputStream?,
): String {
    if (status in 300..399) {
        throw ApiException(ApiError.UNKNOWN, "the backend answered with a redirect")
    }
    if (declaredLength > 0 && !TransportSecurity.lengthAcceptable(declaredLength)) {
        throw ApiException(ApiError.PAYLOAD_TOO_LARGE, "the response is too large")
    }
    val text = readCapped(stream)
    if (!TransportSecurity.looksLikeJson(contentType, text)) {
        throw ApiException(ApiError.UNKNOWN, "the backend answered with something that is not JSON")
    }
    return text
}

/**
 * The read cap, applied while reading rather than after.
 *
 * A hostile server that never ends its body is the case a declared length does not cover, so
 * the limit is enforced on every chunk instead of on the `Content-Length` header.
 */
private fun readCapped(stream: InputStream?): String {
    if (stream == null) return ""
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    stream.use { input ->
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (output.size() + read > TransportSecurity.MAX_RESPONSE_BYTES) {
                throw ApiException(ApiError.PAYLOAD_TOO_LARGE, "the response is too large")
            }
            output.write(buffer, 0, read)
        }
    }
    val decoder =
        StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
    return try {
        decoder.decode(ByteBuffer.wrap(output.toByteArray())).toString()
    } catch (error: java.nio.charset.CharacterCodingException) {
        throw ApiException(ApiError.UNKNOWN, "the backend answered with invalid UTF-8", cause = error)
    }
}
