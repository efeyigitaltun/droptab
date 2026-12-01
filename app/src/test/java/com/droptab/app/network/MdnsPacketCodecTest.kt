package com.droptab.app.network

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class MdnsPacketCodecTest {
    private val phoneAddress = InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 42)) as Inet4Address

    @Test
    fun respondsToDroptabLocalAQueryWithTheActiveIpv4Address() {
        val response = MdnsPacketCodec.createResponse(query("droptab.local", TYPE_A), phoneAddress)

        assertNotNullAnswer(response, expectedType = TYPE_A)
    }

    @Test
    fun answersAnyQueryWithAnARecord() {
        val response = MdnsPacketCodec.createResponse(query("DROPTAB.LOCAL", TYPE_ANY), phoneAddress)

        assertNotNullAnswer(response, expectedType = TYPE_A)
    }

    @Test
    fun ignoresOtherNamesAndUnsupportedTypes() {
        assertNull(MdnsPacketCodec.createResponse(query("other.local", TYPE_A), phoneAddress))
        assertNull(MdnsPacketCodec.createResponse(query("droptab.local", 28), phoneAddress))
    }

    private fun assertNotNullAnswer(response: ByteArray?, expectedType: Int) {
        requireNotNull(response)
        assertEquals(0x8400, response.readU16(2))
        assertEquals(0, response.readU16(4))
        assertEquals(1, response.readU16(6))

        val (name, afterName) = response.readName(12)
        assertEquals("droptab.local", name)
        assertEquals(expectedType, response.readU16(afterName))
        assertEquals(0x8001, response.readU16(afterName + 2))
        assertEquals(120L, response.readU32(afterName + 4))
        assertEquals(4, response.readU16(afterName + 8))
        assertArrayEquals(phoneAddress.address, response.copyOfRange(afterName + 10, afterName + 14))
    }

    private fun query(name: String, type: Int): ByteArray = ByteArrayOutputStream().use { bytes ->
        DataOutputStream(bytes).use { output ->
            output.writeShort(0)
            output.writeShort(0)
            output.writeShort(1)
            output.writeShort(0)
            output.writeShort(0)
            output.writeShort(0)
            name.split('.').forEach { label ->
                val encoded = label.toByteArray(Charsets.US_ASCII)
                output.writeByte(encoded.size)
                output.write(encoded)
            }
            output.writeByte(0)
            output.writeShort(type)
            output.writeShort(CLASS_IN)
        }
        bytes.toByteArray()
    }

    private fun ByteArray.readU16(offset: Int): Int =
        ((this[offset].toInt() and 0xff) shl 8) or (this[offset + 1].toInt() and 0xff)

    private fun ByteArray.readU32(offset: Int): Long =
        ((this[offset].toLong() and 0xff) shl 24) or
            ((this[offset + 1].toLong() and 0xff) shl 16) or
            ((this[offset + 2].toLong() and 0xff) shl 8) or
            (this[offset + 3].toLong() and 0xff)

    private fun ByteArray.readName(start: Int): Pair<String, Int> {
        val labels = mutableListOf<String>()
        var cursor = start
        while (true) {
            val length = this[cursor++].toInt() and 0xff
            if (length == 0) return labels.joinToString(".") to cursor
            labels += String(this, cursor, length, Charsets.US_ASCII)
            cursor += length
        }
    }

    private companion object {
        const val TYPE_A = 1
        const val TYPE_ANY = 255
        const val CLASS_IN = 1
    }
}
