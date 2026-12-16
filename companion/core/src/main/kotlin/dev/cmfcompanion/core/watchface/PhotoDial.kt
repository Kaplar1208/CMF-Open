package dev.cmfcompanion.core.watchface

import dev.cmfcompanion.core.protocol.Bytes

/** An RGBA image, 4 bytes per pixel, row-major. */
class Rgba(val width: Int, val height: Int, val data: ByteArray = ByteArray(width * height * 4)) {
    init {
        require(data.size == width * height * 4) { "RGBA buffer has the wrong size" }
    }

    fun pixel(x: Int, y: Int): IntArray {
        val i = (y * width + x) * 4
        return IntArray(4) { data[i + it].toInt() and 0xff }
    }

    companion object {
        fun solid(size: Int, value: Int): Rgba = Rgba(size, size, ByteArray(size * size * 4) { value.toByte() })
    }
}

class DialFormatError(message: String) : Exception(message)

/**
 * Photo watchface container: `magic | 0x12 | 8 x 00 | lenFull | FULL block | THUMB block | magic`,
 * where each block is `dims u32 | len u32 | LZ4(RGB565 LE)` and dims = cf | w << 10 | h << 21.
 * Port of web/src/lib/watchface/photo.ts.
 */
object PhotoDial {
    val MAGIC: ByteArray = Bytes.bytesOf(0x6c, 0x8d, 0xc4, 0xa5)
    const val CF_RGB565 = 4
    const val SCREEN = 466
    const val THUMB = 270

    fun dimsWord(w: Int, h: Int, cf: Int = CF_RGB565): Long =
        ((cf and 0x1f) or ((w and 0x7ff) shl 10) or ((h and 0x7ff) shl 21)).toLong() and 0xffffffffL

    /** RGBA -> RGB565 little-endian, blacking out everything outside the round panel. */
    fun toRgb565(img: Rgba, roundMask: Boolean = true): ByteArray {
        val w = img.width
        val h = img.height
        val d = img.data
        val out = ByteArray(w * h * 2)
        val cx = (w - 1) / 2.0
        val cy = (h - 1) / 2.0
        val r2 = (w / 2.0) * (h / 2.0)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                if (roundMask && (x - cx) * (x - cx) + (y - cy) * (y - cy) > r2) continue
                val a = (d[i * 4 + 3].toInt() and 0xff) / 255.0
                val r = ((d[i * 4].toInt() and 0xff) * a).toInt()
                val g = ((d[i * 4 + 1].toInt() and 0xff) * a).toInt()
                val b = ((d[i * 4 + 2].toInt() and 0xff) * a).toInt()
                val v = ((r shr 3) shl 11) or ((g shr 2) shl 5) or (b shr 3)
                out[i * 2] = v.toByte()
                out[i * 2 + 1] = (v shr 8).toByte()
            }
        }
        return out
    }

    fun fromRgb565(raw: ByteArray, width: Int, height: Int): Rgba {
        val data = ByteArray(width * height * 4)
        for (i in 0 until width * height) {
            val v = (raw[i * 2].toInt() and 0xff) or ((raw[i * 2 + 1].toInt() and 0xff) shl 8)
            data[i * 4] = (((v shr 11) and 0x1f) shl 3).toByte()
            data[i * 4 + 1] = (((v shr 5) and 0x3f) shl 2).toByte()
            data[i * 4 + 2] = ((v and 0x1f) shl 3).toByte()
            data[i * 4 + 3] = 0xff.toByte()
        }
        return Rgba(width, height, data)
    }

    private fun block(img: Rgba): ByteArray {
        val packed = Lz4.compress(toRgb565(img))
        return Bytes.concat(Bytes.u32le(dimsWord(img.width, img.height), packed.size.toLong()), packed)
    }

    /** Builds a container from images already sized to [SCREEN] and [THUMB] pixels. */
    fun build(full: Rgba, thumb: Rgba): ByteArray {
        val f = block(full)
        return Bytes.concat(MAGIC, Bytes.u32le(0x12, 0, 0, f.size.toLong()), f, block(thumb), MAGIC)
    }

    fun parse(blob: ByteArray): Pair<Rgba, Rgba> {
        fun magicAt(pos: Int) = MAGIC.indices.all { blob[pos + it] == MAGIC[it] }
        if (blob.size < 32 || !magicAt(0) || !magicAt(blob.size - 4)) throw DialFormatError("missing photo dial magic")
        val lenFull = Bytes.u32le(blob, 16).toInt()
        val images = mutableListOf<Rgba>()
        var pos = 20
        for (end in listOf(20 + lenFull, blob.size - 4)) {
            val word = Bytes.u32le(blob, pos)
            val cf = (word and 0x1f).toInt()
            val width = ((word ushr 10) and 0x7ff).toInt()
            val height = ((word ushr 21) and 0x7ff).toInt()
            val n = Bytes.u32le(blob, pos + 4).toInt()
            if (cf != CF_RGB565) throw DialFormatError("unsupported color format $cf")
            if (pos + 8 + n != end) throw DialFormatError("block length does not match container layout")
            val raw = try {
                Lz4.decompress(blob.copyOfRange(pos + 8, pos + 8 + n), width * height * 2)
            } catch (e: IllegalArgumentException) {
                throw DialFormatError(e.message ?: "corrupt LZ4 block")
            }
            images += fromRgb565(raw, width, height)
            pos += 8 + n
        }
        return images[0] to images[1]
    }
}
