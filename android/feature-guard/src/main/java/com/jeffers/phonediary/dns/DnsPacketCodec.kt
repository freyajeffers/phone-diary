package com.jeffers.phonediary.dns

/**
 * Minimal, pure-Kotlin RFC 1035 DNS packet parser and IPv4/UDP response builder.
 *
 * Structurally restricted to IPv4 + UDP port 53 DNS queries. TCP, HTTPS, and all non-DNS
 * payloads are ignored so the local VPN never inspects application traffic.
 */
object DnsPacketCodec {
    private const val IPV4_VERSION = 4
    private const val PROTOCOL_UDP = 17
    private const val DNS_PORT = 53
    private const val MIN_IPV4_HEADER_BYTES = 20
    private const val UDP_HEADER_BYTES = 8
    private const val DNS_HEADER_BYTES = 12
    private const val DNS_MAX_POINTER_JUMPS = 16
    private const val DNS_MAX_LABEL_BYTES = 63
    private const val DNS_FLAG_RESPONSE = 0x8000
    private const val DNS_FLAG_RD = 0x0100
    private const val DNS_FLAG_RA = 0x0080
    private const val DNS_RCODE_NXDOMAIN = 0x0003
    private const val DEFAULT_TTL = 64
    private const val BYTE_MASK = 0xFF
    private const val SHORT_MASK = 0xFFFF
    private const val POINTER_MASK = 0xC0
    private const val POINTER_OFFSET_MASK = 0x3F
    private const val WORD_BITS = 16
    private const val BYTE_BITS = 8

    data class ParsedDnsQuery(
        val domain: String,
        val transactionId: Int,
        val sourceIp: ByteArray,
        val destIp: ByteArray,
        val sourcePort: Int,
        val destPort: Int,
        val dnsPayload: ByteArray,
    )

    /**
     * Parses an IPv4/UDP packet from the TUN interface if and only if it is a valid DNS query
     * targeting UDP port 53. Returns null for any non-IPv4, non-UDP, non-port-53, or malformed packet.
     */
    fun parseIpv4UdpDnsQuery(
        packet: ByteArray,
        length: Int = packet.size,
    ): ParsedDnsQuery? {
        if (length < MIN_IPV4_HEADER_BYTES + UDP_HEADER_BYTES + DNS_HEADER_BYTES) return null
        val version = (packet[0].toInt() ushr 4) and 0x0F
        if (version != IPV4_VERSION) return null
        val ihl = (packet[0].toInt() and 0x0F) * 4
        if (ihl < MIN_IPV4_HEADER_BYTES || length < ihl + UDP_HEADER_BYTES + DNS_HEADER_BYTES) return null
        val protocol = packet[9].toInt() and BYTE_MASK
        if (protocol != PROTOCOL_UDP) return null

        val sourceIp = packet.copyOfRange(12, 16)
        val destIp = packet.copyOfRange(16, 20)
        val sourcePort = readUint16(packet, ihl)
        val destPort = readUint16(packet, ihl + 2)
        if (destPort != DNS_PORT) return null

        val udpLength = readUint16(packet, ihl + 4)
        val dnsOffset = ihl + UDP_HEADER_BYTES
        val dnsLength = udpLength - UDP_HEADER_BYTES
        if (dnsLength < DNS_HEADER_BYTES || dnsOffset + dnsLength > length) return null

        val dnsPayload = packet.copyOfRange(dnsOffset, dnsOffset + dnsLength)
        val flags = readUint16(dnsPayload, 2)
        val isResponse = (flags and DNS_FLAG_RESPONSE) != 0
        if (isResponse) return null
        val qdCount = readUint16(dnsPayload, 4)
        if (qdCount < 1) return null

        val domain = parseQname(dnsPayload, DNS_HEADER_BYTES) ?: return null
        return ParsedDnsQuery(
            domain = domain,
            transactionId = readUint16(dnsPayload, 0),
            sourceIp = sourceIp,
            destIp = destIp,
            sourcePort = sourcePort,
            destPort = destPort,
            dnsPayload = dnsPayload,
        )
    }

    /** Builds a DNS NXDOMAIN response payload (RCODE = 3) for a blocked query. */
    fun buildNxdomainDnsPayload(queryPayload: ByteArray): ByteArray {
        if (queryPayload.size < DNS_HEADER_BYTES) return ByteArray(0)
        val response = queryPayload.copyOf()
        val requestFlags = readUint16(queryPayload, 2)
        val rdBit = requestFlags and DNS_FLAG_RD
        val responseFlags = DNS_FLAG_RESPONSE or rdBit or DNS_FLAG_RA or DNS_RCODE_NXDOMAIN
        writeUint16(response, 2, responseFlags)
        // Keep QDCOUNT, zero ANCOUNT / NSCOUNT / ARCOUNT.
        writeUint16(response, 6, 0)
        writeUint16(response, 8, 0)
        writeUint16(response, 10, 0)
        return response
    }

    /** Wraps a DNS response payload into an IPv4/UDP packet addressed back to the original requester. */
    fun buildIpv4UdpResponse(
        query: ParsedDnsQuery,
        dnsResponsePayload: ByteArray,
    ): ByteArray {
        val udpLength = UDP_HEADER_BYTES + dnsResponsePayload.size
        val totalLength = MIN_IPV4_HEADER_BYTES + udpLength
        val out = ByteArray(totalLength)

        // IPv4 header
        out[0] = 0x45.toByte()
        out[1] = 0
        writeUint16(out, 2, totalLength)
        writeUint16(out, 4, query.transactionId)
        writeUint16(out, 6, 0x4000) // Don't Fragment
        out[8] = DEFAULT_TTL.toByte()
        out[9] = PROTOCOL_UDP.toByte()
        writeUint16(out, 10, 0) // Checksum placeholder
        System.arraycopy(query.destIp, 0, out, 12, 4)
        System.arraycopy(query.sourceIp, 0, out, 16, 4)
        writeUint16(out, 10, computeIpv4Checksum(out, MIN_IPV4_HEADER_BYTES))

        // UDP header (checksum 0 is valid for IPv4 UDP per RFC 768)
        writeUint16(out, MIN_IPV4_HEADER_BYTES, query.destPort)
        writeUint16(out, MIN_IPV4_HEADER_BYTES + 2, query.sourcePort)
        writeUint16(out, MIN_IPV4_HEADER_BYTES + 4, udpLength)
        writeUint16(out, MIN_IPV4_HEADER_BYTES + 6, 0)

        System.arraycopy(dnsResponsePayload, 0, out, MIN_IPV4_HEADER_BYTES + UDP_HEADER_BYTES, dnsResponsePayload.size)
        return out
    }

    internal fun parseQname(
        dns: ByteArray,
        startOffset: Int,
    ): String? {
        val labels = mutableListOf<String>()
        var offset = startOffset
        var jumps = 0
        while (offset < dns.size && jumps < DNS_MAX_POINTER_JUMPS) {
            val len = dns[offset].toInt() and BYTE_MASK
            if (len == 0) break
            if ((len and POINTER_MASK) == POINTER_MASK) {
                if (offset + 1 >= dns.size) return null
                val ptr = ((len and POINTER_OFFSET_MASK) shl BYTE_BITS) or (dns[offset + 1].toInt() and BYTE_MASK)
                if (ptr >= dns.size) return null
                offset = ptr
                jumps++
                continue
            }
            if (len > DNS_MAX_LABEL_BYTES || offset + 1 + len > dns.size) return null
            val label = String(dns, offset + 1, len, Charsets.US_ASCII)
            labels.add(label.lowercase())
            offset += 1 + len
        }
        if (labels.isEmpty() || jumps >= DNS_MAX_POINTER_JUMPS) return null
        return labels.joinToString(".")
    }

    internal fun computeIpv4Checksum(
        header: ByteArray,
        headerLength: Int,
    ): Int {
        var sum = 0
        var i = 0
        while (i < headerLength) {
            val word = readUint16(header, i)
            sum += word
            while ((sum ushr WORD_BITS) != 0) {
                sum = (sum and SHORT_MASK) + (sum ushr WORD_BITS)
            }
            i += 2
        }
        return sum.inv() and SHORT_MASK
    }

    private fun readUint16(
        buf: ByteArray,
        offset: Int,
    ): Int = ((buf[offset].toInt() and BYTE_MASK) shl BYTE_BITS) or (buf[offset + 1].toInt() and BYTE_MASK)

    private fun writeUint16(
        buf: ByteArray,
        offset: Int,
        value: Int,
    ) {
        buf[offset] = ((value ushr BYTE_BITS) and BYTE_MASK).toByte()
        buf[offset + 1] = (value and BYTE_MASK).toByte()
    }
}
