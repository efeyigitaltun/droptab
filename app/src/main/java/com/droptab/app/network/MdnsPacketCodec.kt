package com.droptab.app.network

import java.io.ByteArrayOutputStream
import java.net.Inet4Address

/** Minimal mDNS A/ANY query parser and authoritative IPv4 answer encoder. */
internal object MdnsPacketCodec {
    private const val DNS_HEADER_SIZE = 12
    private const val DNS_TYPE_A = 1
    private const val DNS_TYPE_ANY = 255
    private const val DNS_CLASS_IN = 1
    private const val RESPONSE_FLAGS = 0x8400
    private const val CACHE_FLUSH_IN = 0x8001
    private const val RESPONSE_TTL_SECONDS = 120L
    private const val TARGET_NAME = "droptab.local"

    fun createResponse(query: ByteArray, address: Inet4Address): ByteArray? {
        if (query.size < DNS_HEADER_SIZE) return null
        val flags = readUnsignedShort(query, 2)
        if (flags and 0x8000 != 0 || flags and 0x7800 != 0) return null

        val questionCount = readUnsignedShort(query, 4)
        var cursor = DNS_HEADER_SIZE
        var matchesTarget = false
        repeat(questionCount) {
            val name = decodeName(query, cursor) ?: return null
            cursor = name.nextOffset
            if (cursor + 4 > query.size) return null

            val type = readUnsignedShort(query, cursor)
            val recordClass = readUnsignedShort(query, cursor + 2) and 0x7fff
            if (
                name.value.equals(TARGET_NAME, ignoreCase = true) &&
                recordClass == DNS_CLASS_IN &&
                (type == DNS_TYPE_A || type == DNS_TYPE_ANY)
            ) {
                matchesTarget = true
            }
            cursor += 4
        }
        if (!matchesTarget) return null

        return ByteArrayOutputStream(64).apply {
            writeUnsignedShort(0) // RFC 6762 mDNS messages use a zero transaction ID.
            writeUnsignedShort(RESPONSE_FLAGS)
            writeUnsignedShort(0) // Questions are not repeated in the answer.
            writeUnsignedShort(1)
            writeUnsignedShort(0)
            writeUnsignedShort(0)
            writeName(TARGET_NAME)
            writeUnsignedShort(DNS_TYPE_A)
            writeUnsignedShort(CACHE_FLUSH_IN)
            writeUnsignedInt(RESPONSE_TTL_SECONDS)
            writeUnsignedShort(4)
            write(address.address)
        }.toByteArray()
    }

    private data class DecodedName(val value: String, val nextOffset: Int)

    private fun decodeName(packet: ByteArray, startOffset: Int): DecodedName? {
        if (startOffset !in packet.indices) return null
        val labels = mutableListOf<String>()
        val visitedPointers = mutableSetOf<Int>()
        var cursor = startOffset
        var nextOffset = -1
        var encodedLength = 1

        while (cursor < packet.size) {
            val length = packet[cursor].toInt() and 0xff
            when {
                length and 0xc0 == 0xc0 -> {
                    if (cursor + 1 >= packet.size) return null
                    val pointer = ((length and 0x3f) shl 8) or (packet[cursor + 1].toInt() and 0xff)
                    if (pointer !in packet.indices || !visitedPointers.add(pointer)) return null
                    if (nextOffset == -1) nextOffset = cursor + 2
                    cursor = pointer
                }
                length and 0xc0 != 0 -> return null
                length == 0 -> {
                    if (nextOffset == -1) nextOffset = cursor + 1
                    return DecodedName(labels.joinToString("."), nextOffset)
                }
                else -> {
                    if (length > 63 || cursor + 1 + length > packet.size) return null
                    encodedLength += length + 1
                    if (encodedLength > 255) return null
                    labels += String(packet, cursor + 1, length, Charsets.ISO_8859_1)
                    cursor += length + 1
                }
            }
            if (visitedPointers.size > 16) return null
        }
        return null
    }

    private fun ByteArrayOutputStream.writeName(name: String) {
        name.split('.').forEach { label ->
            val bytes = label.toByteArray(Charsets.US_ASCII)
            require(bytes.size in 1..63)
            write(bytes.size)
            write(bytes)
        }
        write(0)
    }

    private fun ByteArrayOutputStream.writeUnsignedShort(value: Int) {
        write((value ushr 8) and 0xff)
        write(value and 0xff)
    }

    private fun ByteArrayOutputStream.writeUnsignedInt(value: Long) {
        write(((value ushr 24) and 0xff).toInt())
        write(((value ushr 16) and 0xff).toInt())
        write(((value ushr 8) and 0xff).toInt())
        write((value and 0xff).toInt())
    }

    private fun readUnsignedShort(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)
}
