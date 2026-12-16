package dev.cmfcompanion.core.watchface

import java.io.ByteArrayOutputStream

/**
 * LZ4 block format (no frame header), as produced by python-lz4's
 * `lz4.block.compress(store_size=False)`. Port of web/src/lib/watchface/lz4.ts.
 */
object Lz4 {
    private const val MIN_MATCH = 4
    private const val LAST_LITERALS = 5
    private const val MF_LIMIT = 12
    private const val HASH_LOG = 16

    private fun ByteArrayOutputStream.writeLength(value: Int) {
        var n = value
        while (n >= 255) {
            write(255)
            n -= 255
        }
        write(n)
    }

    fun compress(src: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(src.size / 2 + 16)
        val table = IntArray(1 shl HASH_LOG) { -1 }
        fun u(i: Int) = src[i].toInt() and 0xff
        fun read32(i: Int) = u(i) or (u(i + 1) shl 8) or (u(i + 2) shl 16) or (u(i + 3) shl 24)
        fun hash(v: Int) = (v * -1640531535) ushr (32 - HASH_LOG) // 2654435761 as Int32
        var anchor = 0
        var i = 0
        val limit = src.size - MF_LIMIT

        fun emit(litEnd: Int, matchLen: Int, offset: Int) {
            val lit = litEnd - anchor
            val token = (minOf(lit, 15) shl 4) or (if (matchLen > 0) minOf(matchLen - MIN_MATCH, 15) else 0)
            out.write(token)
            if (lit >= 15) out.writeLength(lit - 15)
            out.write(src, anchor, lit)
            if (matchLen == 0) return
            out.write(offset and 0xff)
            out.write(offset shr 8)
            if (matchLen - MIN_MATCH >= 15) out.writeLength(matchLen - MIN_MATCH - 15)
        }

        while (i < limit) {
            val v = read32(i)
            val h = hash(v)
            val ref = table[h]
            table[h] = i
            if (ref < 0 || i - ref > 0xffff || read32(ref) != v) {
                i++
                continue
            }
            var len = MIN_MATCH
            val maxLen = src.size - LAST_LITERALS - i
            while (len < maxLen && src[ref + len] == src[i + len]) len++
            emit(i, len, i - ref)
            i += len
            anchor = i
        }
        emit(src.size, 0, 0)
        return out.toByteArray()
    }

    fun decompress(src: ByteArray, size: Int): ByteArray {
        val out = ByteArray(size)
        var ip = 0
        var op = 0
        fun next() = src[ip++].toInt() and 0xff
        while (ip < src.size) {
            val token = next()
            var lit = token shr 4
            if (lit == 15) {
                do {
                    val b = next()
                    lit += b
                } while (b == 255)
            }
            if (op + lit > size || ip + lit > src.size) throw IllegalArgumentException("corrupt LZ4 block")
            src.copyInto(out, op, ip, ip + lit)
            ip += lit
            op += lit
            if (ip >= src.size) break
            val offset = next() or (next() shl 8)
            if (offset == 0 || offset > op) throw IllegalArgumentException("corrupt LZ4 block")
            var len = (token and 15) + MIN_MATCH
            if ((token and 15) == 15) {
                do {
                    val b = next()
                    len += b
                } while (b == 255)
            }
            if (op + len > size) throw IllegalArgumentException("LZ4 output larger than expected")
            repeat(len) {
                out[op] = out[op - offset]
                op++
            }
        }
        if (op != size) throw IllegalArgumentException("LZ4 produced $op bytes, expected $size")
        return out
    }
}
