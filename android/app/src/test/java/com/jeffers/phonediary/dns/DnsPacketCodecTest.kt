package com.jeffers.phonediary.dns

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DnsPacketCodecTest {
    @Test
    fun `parses valid IPv4 UDP DNS query and builds NXDOMAIN response`() {
        val dnsQuery = buildDnsQueryBytes(txId = 0x1234, labels = listOf("www", "bet365", "com"))
        val packet =
            buildIpv4UdpPacket(
                srcIp = byteArrayOf(10, 111, 222.toByte(), 2),
                dstIp = byteArrayOf(10, 111, 222.toByte(), 1),
                srcPort = 54321,
                dstPort = 53,
                payload = dnsQuery,
            )

        val parsed = DnsPacketCodec.parseIpv4UdpDnsQuery(packet)
        assertNotNull(parsed)
        assertEquals("www.bet365.com", parsed!!.domain)
        assertEquals(0x1234, parsed.transactionId)
        assertEquals(54321, parsed.sourcePort)
        assertEquals(53, parsed.destPort)

        val nxdomain = DnsPacketCodec.buildNxdomainDnsPayload(parsed.dnsPayload)
        val flags = ((nxdomain[2].toInt() and 0xFF) shl 8) or (nxdomain[3].toInt() and 0xFF)
        assertEquals(0x8183, flags) // QR=1, RD=1, RA=1, RCODE=3 (NXDOMAIN)

        val responsePacket = DnsPacketCodec.buildIpv4UdpResponse(parsed, nxdomain)
        // Source and destination IPv4 addresses are swapped.
        assertArrayEquals(parsed.destIp, responsePacket.copyOfRange(12, 16))
        assertArrayEquals(parsed.sourceIp, responsePacket.copyOfRange(16, 20))
        // IPv4 header checksum validates to 0 when recomputed over header including checksum.
        assertEquals(0, DnsPacketCodec.computeIpv4Checksum(responsePacket, 20))
    }

    @Test
    fun `rejects non-UDP and non-port-53 packets`() {
        val dnsQuery = buildDnsQueryBytes(txId = 0x2222, labels = listOf("example", "org"))
        val wrongPort =
            buildIpv4UdpPacket(
                srcIp = byteArrayOf(10, 0, 0, 2),
                dstIp = byteArrayOf(10, 0, 0, 1),
                srcPort = 40000,
                dstPort = 443,
                payload = dnsQuery,
            )
        assertNull(DnsPacketCodec.parseIpv4UdpDnsQuery(wrongPort))

        // Flip protocol byte from UDP (17) to TCP (6).
        val tcpPacket = wrongPort.copyOf()
        tcpPacket[9] = 6
        assertNull(DnsPacketCodec.parseIpv4UdpDnsQuery(tcpPacket))
    }

    private fun buildDnsQueryBytes(
        txId: Int,
        labels: List<String>,
    ): ByteArray {
        val qnameBytes =
            buildList {
                for (label in labels) {
                    add(label.length.toByte())
                    for (ch in label) add(ch.code.toByte())
                }
                add(0.toByte())
            }
        val out = ByteArray(12 + qnameBytes.size + 4)
        out[0] = ((txId ushr 8) and 0xFF).toByte()
        out[1] = (txId and 0xFF).toByte()
        out[2] = 0x01 // RD=1
        out[3] = 0x00
        out[5] = 0x01 // QDCOUNT=1
        qnameBytes.forEachIndexed { idx, b -> out[12 + idx] = b }
        val tail = 12 + qnameBytes.size
        out[tail + 1] = 0x01 // QTYPE=A
        out[tail + 3] = 0x01 // QCLASS=IN
        return out
    }

    private fun buildIpv4UdpPacket(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray,
    ): ByteArray {
        val udpLen = 8 + payload.size
        val totalLen = 20 + udpLen
        val out = ByteArray(totalLen)
        out[0] = 0x45.toByte()
        out[2] = ((totalLen ushr 8) and 0xFF).toByte()
        out[3] = (totalLen and 0xFF).toByte()
        out[8] = 64
        out[9] = 17 // UDP
        System.arraycopy(srcIp, 0, out, 12, 4)
        System.arraycopy(dstIp, 0, out, 16, 4)
        out[20] = ((srcPort ushr 8) and 0xFF).toByte()
        out[21] = (srcPort and 0xFF).toByte()
        out[22] = ((dstPort ushr 8) and 0xFF).toByte()
        out[23] = (dstPort and 0xFF).toByte()
        out[24] = ((udpLen ushr 8) and 0xFF).toByte()
        out[25] = (udpLen and 0xFF).toByte()
        System.arraycopy(payload, 0, out, 28, payload.size)
        return out
    }
}
