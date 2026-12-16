package dev.cmfcompanion.core.protocol

import java.security.GeneralSecurityException

/**
 * The 0xF5 frame: `F5 | chunkLen u16 | cmd1 u16 | count u16 | index u16 | cmd2 u16 | chunk` (big-endian).
 * Each chunk is `piece || CRC32_LE(piece)`, AES-encrypted unless the opcode is plaintext.
 * Plaintext frames sent by the watch count the CRC in chunkLen but omit it on the wire.
 * Port of web/src/lib/protocol/frame.ts.
 */
object Frame {
    const val MAGIC = 0xf5
    const val HEADER_LEN = 11
    const val MAX_CHUNK = 1024

    fun isEncrypted(op: Op, key: ByteArray?): Boolean = key != null && !Ops.isPlaintext(op)

    fun chunkCapacity(mtu: Int, encrypted: Boolean): Int {
        val maxWrite = mtu - 3
        val cap = if (encrypted) (maxWrite - HEADER_LEN) / 16 * 16 - 4 - 1 else maxWrite - HEADER_LEN - 4 - 2
        if (cap < 1) throw FrameError("MTU $mtu is too small; negotiate a larger MTU first")
        return cap
    }

    private fun header(chunkLen: Int, op: Op, count: Int, index: Int): ByteArray {
        val h = ByteArray(HEADER_LEN)
        fun put16(at: Int, v: Int) {
            h[at] = (v shr 8).toByte()
            h[at + 1] = v.toByte()
        }
        h[0] = MAGIC.toByte()
        put16(1, chunkLen)
        put16(3, op.cmd1)
        put16(5, count)
        put16(7, index)
        put16(9, op.cmd2)
        return h
    }

    fun encode(
        op: Op,
        payload: ByteArray,
        key: ByteArray?,
        mtu: Int = 247,
        omitPlaintextCrc: Boolean = false,
    ): List<ByteArray> {
        val encrypted = isEncrypted(op, key)
        val cap = chunkCapacity(mtu, encrypted)
        val pieces = (payload.indices step cap).map { payload.copyOfRange(it, minOf(it + cap, payload.size)) }
            .ifEmpty { listOf(ByteArray(0)) }
        return pieces.mapIndexed { i, piece ->
            var body = Bytes.concat(piece, Crypto.crc32le(piece))
            if (encrypted) body = Crypto.aesEncrypt(key!!, body)
            val h = header(body.size, op, pieces.size, i + 1)
            Bytes.concat(h, if (omitPlaintextCrc && !encrypted) piece else body)
        }
    }
}

class FrameError(message: String) : Exception(message)

class Message(val op: Op, val payload: ByteArray) {
    override fun toString(): String = "Message($op, ${payload.size}B)"
}

/** Reassembles a notification byte stream into messages. Thread-safe: calls are serialised. */
class FrameDecoder(private val plaintextCrcOnWire: Boolean = false) {
    @Volatile
    var key: ByteArray? = null
    private var buf = ByteArray(0)
    private val partial = HashMap<Op, MutableList<ByteArray>>()

    @Synchronized
    fun feed(data: ByteArray): List<Message> {
        buf = Bytes.concat(buf, data)
        val out = mutableListOf<Message>()
        while (true) {
            val start = buf.indexOf(Frame.MAGIC.toByte())
            if (start < 0) {
                buf = ByteArray(0)
                return out
            }
            buf = buf.copyOfRange(start, buf.size)
            if (buf.size < Frame.HEADER_LEN) return out
            val chunkLen = Bytes.u16be(buf, 1)
            val op = Op(Bytes.u16be(buf, 3), Bytes.u16be(buf, 9))
            val count = Bytes.u16be(buf, 5)
            val index = Bytes.u16be(buf, 7)
            if (chunkLen > Frame.MAX_CHUNK || count == 0 || index == 0 || index > count) {
                // A stray 0xF5 that isn't a frame start; without this it would stall the stream.
                buf = buf.copyOfRange(1, buf.size)
                continue
            }
            val encrypted = Frame.isEncrypted(op, key)
            val wireLen = if (!encrypted && !plaintextCrcOnWire) maxOf(chunkLen - 4, 0) else chunkLen
            if (buf.size < Frame.HEADER_LEN + wireLen) return out
            val body = buf.copyOfRange(Frame.HEADER_LEN, Frame.HEADER_LEN + wireLen)
            buf = buf.copyOfRange(Frame.HEADER_LEN + wireLen, buf.size)
            val piece = try {
                open(body, encrypted)
            } catch (e: FrameError) {
                // The watch may answer a wrong key with an AUTH_FAILED we can't decrypt.
                if (op != Ops.AUTH_FAILED) throw e
                ByteArray(0)
            }
            if (!encrypted && !plaintextCrcOnWire && buf.size >= 4) {
                // Some firmware does put the CRC of plaintext chunks on the wire.
                val crc = Crypto.crc32le(piece)
                if (crc.contentEquals(buf.copyOf(4))) buf = buf.copyOfRange(4, buf.size)
            }
            if (count <= 1) {
                out += Message(op, piece)
                continue
            }
            val parts = if (index == 1) mutableListOf() else partial[op] ?: mutableListOf()
            parts += piece
            partial[op] = parts
            if (index == count) {
                out += Message(op, Bytes.concat(*parts.toTypedArray()))
                partial.remove(op)
            }
        }
    }

    private fun open(raw: ByteArray, encrypted: Boolean): ByteArray {
        var body = raw
        if (encrypted) {
            body = try {
                Crypto.aesDecrypt(key!!, body)
            } catch (e: GeneralSecurityException) {
                throw FrameError("AES decryption failed (wrong key?)")
            }
        } else if (!plaintextCrcOnWire) {
            return body
        }
        // Seen on a Watch 3 Pro: an APP_NOTIFICATION_ACK decrypts to fewer than 4 bytes, so it
        // carries no CRC. Deliver it as is rather than drop it.
        if (encrypted && body.size < 4) return body
        if (body.size < 4) throw FrameError("chunk shorter than its CRC")
        val piece = body.copyOf(body.size - 4)
        if (!Crypto.crc32le(piece).contentEquals(body.copyOfRange(body.size - 4, body.size))) {
            throw FrameError("CRC mismatch")
        }
        return piece
    }
}
