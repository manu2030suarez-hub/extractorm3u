package com.xuper.inspector

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DnsPacketTest {
    @Test
    fun parsesTraditionalDnsQueryAndDomain() {
        val query = DnsPacket.parseQuery(samplePacket(), samplePacket().size)
        requireNotNull(query)
        assertEquals("www.example.com", DnsPacket.queryName(query.payload))
        assertEquals(53000, query.sourcePort)
        assertArrayEquals(byteArrayOf(192.toByte(), 0, 2, 15), query.sourceIp)
        assertArrayEquals(byteArrayOf(10, 77, 0, 2), query.destinationIp)
    }

    @Test
    fun ignoresPacketsNotAddressedToPrivateDnsEndpoint() {
        val packet = samplePacket()
        packet[19] = 3
        assertNull(DnsPacket.parseQuery(packet, packet.size))
    }

    @Test
    fun buildsIpv4UdpDnsResponseWithReversedAddressesAndPorts() {
        val packet = samplePacket()
        val query = requireNotNull(DnsPacket.parseQuery(packet, packet.size))
        val response = DnsPacket.buildIpv4UdpResponse(query, query.payload)

        assertArrayEquals(byteArrayOf(10, 77, 0, 2), response.copyOfRange(12, 16))
        assertArrayEquals(byteArrayOf(192.toByte(), 0, 2, 15), response.copyOfRange(16, 20))
        assertEquals(53, u16(response, 20))
        assertEquals(53000, u16(response, 22))
        assertEquals(0, ipv4HeaderChecksum(response))
    }

    private fun samplePacket(): ByteArray {
        val dns = byteArrayOf(
            0x12, 0x34, 0x01, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0,
            3, 119, 119, 119, 7, 101, 120, 97, 109, 112, 108, 101,
            3, 99, 111, 109, 0, 0, 1, 0, 1
        )
        val udpLength = 8 + dns.size
        val packet = ByteArray(20 + udpLength)
        packet[0] = 0x45
        put16(packet, 2, packet.size)
        packet[8] = 64
        packet[9] = 17
        byteArrayOf(192.toByte(), 0, 2, 15).copyInto(packet, 12)
        byteArrayOf(10, 77, 0, 2).copyInto(packet, 16)
        put16(packet, 20, 53000)
        put16(packet, 22, 53)
        put16(packet, 24, udpLength)
        dns.copyInto(packet, 28)
        return packet
    }

    private fun put16(data: ByteArray, offset: Int, value: Int) {
        data[offset] = (value ushr 8).toByte()
        data[offset + 1] = value.toByte()
    }

    private fun u16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 255) shl 8) or (data[offset + 1].toInt() and 255)

    private fun ipv4HeaderChecksum(data: ByteArray): Int {
        var sum = 0L
        for (i in 0 until 20 step 2) {
            sum += (((data[i].toInt() and 255) shl 8) or (data[i + 1].toInt() and 255)).toLong()
        }
        while ((sum ushr 16) != 0L) sum = (sum and 0xFFFF) + (sum ushr 16)
        return sum.inv().toInt() and 0xFFFF
    }
}
