package dev.cmfcompanion.core.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom

/** Byte helpers, port of web/src/lib/protocol/bytes.ts. */
object Bytes {
    private val random = SecureRandom()

    fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArray(parts.sumOf { it.size })
        var pos = 0
        for (p in parts) {
            p.copyInto(out, pos)
            pos += p.size
        }
        return out
    }

    fun utf8(text: String): ByteArray = text.toByteArray(Charsets.UTF_8)

    /** UTF-8 encode, cut to at most [size] bytes without splitting a code point. */
    fun clip(text: String, size: Int): ByteArray {
        val raw = utf8(text)
        if (raw.size <= size) return raw
        var end = size
        while (end > 0 && (raw[end].toInt() and 0xc0) == 0x80) end--
        return raw.copyOf(end)
    }

    /** [clip] padded with zeros to exactly [size] bytes. */
    fun fixed(text: String, size: Int): ByteArray = clip(text, size).copyOf(size)

    /** Decodes UTF-8, ignoring trailing zero padding. */
    fun str(data: ByteArray, from: Int = 0, to: Int = data.size): String {
        var end = minOf(to, data.size)
        val start = minOf(from, end)
        while (end > start && data[end - 1].toInt() == 0) end--
        return String(data, start, end - start, Charsets.UTF_8)
    }

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }

    fun u32be(n: Long): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(n.toInt()).array()

    fun u32le(vararg values: Long): ByteArray {
        val buf = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (v in values) buf.putInt(v.toInt())
        return buf.array()
    }

    fun u8(data: ByteArray, at: Int): Int = data[at].toInt() and 0xff

    fun u16be(data: ByteArray, at: Int): Int = (u8(data, at) shl 8) or u8(data, at + 1)

    fun u32be(data: ByteArray, at: Int): Long =
        ByteBuffer.wrap(data, at, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffffffffL

    fun u32le(data: ByteArray, at: Int): Long =
        ByteBuffer.wrap(data, at, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL

    fun bytesOf(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }
}
