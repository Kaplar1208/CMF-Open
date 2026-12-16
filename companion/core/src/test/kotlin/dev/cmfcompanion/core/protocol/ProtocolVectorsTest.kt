package dev.cmfcompanion.core.protocol

import dev.cmfcompanion.core.hexToBytes
import dev.cmfcompanion.core.toHex
import dev.cmfcompanion.core.watchface.Lz4
import dev.cmfcompanion.core.watchface.PhotoDial
import dev.cmfcompanion.core.watchface.Rgba
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Port of web/src/lib/protocol.test.ts: byte-for-byte parity with the Python/TS implementations. */
class ProtocolVectorsTest {
    private val v: JsonObject =
        Json.parseToJsonElement(javaClass.getResource("/vectors.json")!!.readText()).jsonObject

    private fun s(name: String) = v[name]!!.jsonPrimitive.content
    private fun list(name: String) = v[name]!!.jsonArray.map { it.jsonPrimitive.content }
    private val key = s("key").hexToBytes()
    private fun fill(b: Int) = ByteArray(16) { b.toByte() }

    @Test
    fun derivesTheSameKeys() {
        assertEquals(s("authkey"), Crypto.deriveAuthkey(fill(1), fill(2), fill(3)).toHex())
        assertEquals(s("sessionKey"), Crypto.deriveSessionKey(fill(4), key).toHex())
        assertEquals(s("sign"), Crypto.sign(fill(1), fill(3)).toHex())
        assertEquals(s("crc"), Crypto.crc32le(Bytes.utf8("cmfkit")).toHex())
    }

    @Test
    fun buildsTheSamePayloads() {
        assertEquals(
            s("notification"),
            Payloads.notification("Hi", "from cmfkit ✓", Payloads.Icons.GENERIC, 1_700_000_000).toHex(),
        )
        assertEquals(s("music"), Payloads.musicInfo("Focus 24:59", "Pomodoro - 0 done", Payloads.MUSIC_PAUSED).toHex())
        assertEquals(s("weather"), Payloads.weather("Lisbon", 21).toHex())
        assertEquals(
            s("contacts"),
            Payloads.contacts(listOf(Contact("Lap 1", "00:42"), Contact("Ä long name ".repeat(4), "x"))).toHex(),
        )
        assertEquals(s("timeSync"), Payloads.timeSync(1_700_000_000, 3600).toHex())
        assertEquals(s("photoInit"), Payloads.photoDialInit(12345, 2, 56, 77, 0xf800).toHex())
    }

    @Test
    fun encodesIdenticalEncryptedAndPlaintextFrames() {
        assertEquals(list("musicFrames"), Frame.encode(Ops.MUSIC_INFO_SET, s("music").hexToBytes(), key, 64).map { it.toHex() })
        val plain = ByteArray(200) { it.toByte() }
        assertEquals(list("plainFrames"), Frame.encode(Ops.WF_CHUNK_WRITE, plain, key, 64).map { it.toHex() })
    }

    @Test
    fun decodesSplitNotificationsAndWatchStylePlaintext() {
        val dec = FrameDecoder(plaintextCrcOnWire = true).apply { key = this@ProtocolVectorsTest.key }
        val wire = list("musicFrames").joinToString("").hexToBytes()
        val out = dec.feed(wire.copyOf(7)) + dec.feed(wire.copyOfRange(7, wire.size))
        assertEquals(1, out.size)
        assertEquals(MusicInfo(1, "Focus 24:59", "Pomodoro - 0 done"), Payloads.parseMusicInfo(out[0].payload))

        val watch = FrameDecoder(plaintextCrcOnWire = false)
        val reply = watch.feed(list("watchFrames").joinToString("").hexToBytes()).single()
        assertContentEquals(ByteArray(48), reply.payload)
    }

    @Test
    fun parsesAPythonBuiltPhotoWatchface() {
        val (full, thumb) = PhotoDial.parse(s("dial").hexToBytes())
        assertEquals(listOf(40, 20), listOf(full.width, thumb.width))
        assertEquals(listOf(120, 120, 128), full.pixel(20, 20).take(3))
    }

    @Test
    fun lz4RoundTripsCompressibleAndRandomData() {
        val runs = ByteArray(70_000) { ((it shr 9) and 0xff).toByte() }
        val noise = ByteArray(5000).also { Random(1).nextBytes(it) }
        for (src in listOf(runs, noise, ByteArray(3), ByteArray(0))) {
            assertContentEquals(src, Lz4.decompress(Lz4.compress(src), src.size))
        }
        assertTrue(Lz4.compress(runs).size < runs.size / 20)
    }

    @Test
    fun buildsAContainerTheParserAccepts() {
        val blob = PhotoDial.build(Rgba.solid(PhotoDial.SCREEN, 255), Rgba.solid(PhotoDial.THUMB, 255))
        val (full, _) = PhotoDial.parse(blob)
        assertEquals(466, full.width)
        assertEquals(listOf(248, 252, 248), full.pixel(233, 233).take(3))
        assertEquals(listOf(0, 0, 0), full.pixel(0, 0).take(3))
    }

    @Test
    fun skipsAPlaintextCrcTheWatchDidPutOnTheWire() {
        val pairReply = ByteArray(48) { it.toByte() }
        val withCrc = Frame.encode(Ops.AUTH_PAIR_REPLY, pairReply, null).single()
        val next = Frame.encode(Ops.AUTH_WATCH_MAC, "D0C0FFEE5485".hexToBytes(), key).single()
        val dec = FrameDecoder()
        assertEquals(listOf(48), dec.feed(withCrc).map { it.payload.size })
        dec.key = key
        assertEquals(listOf("d0c0ffee5485"), dec.feed(next).map { it.payload.toHex() })
    }

    @Test
    fun resyncsPastAStrayMagicByte() {
        val mac = Frame.encode(Ops.AUTH_WATCH_MAC, "D0C0FFEE5485".hexToBytes(), key).single()
        val dec = FrameDecoder().apply { key = this@ProtocolVectorsTest.key }
        val junk = "f5ffff00010002ffff".hexToBytes()
        assertEquals(listOf("d0c0ffee5485"), dec.feed(Bytes.concat(junk, mac)).map { it.payload.toHex() })
    }

    @Test
    fun deliversAnAuthFailedItCannotDecrypt() {
        val failed = Frame.encode(Ops.AUTH_FAILED, Payloads.POLL, fill(7)).single()
        val dec = FrameDecoder().apply { key = this@ProtocolVectorsTest.key }
        assertEquals(listOf(Ops.AUTH_FAILED), dec.feed(failed).map { it.op })
    }

    @Test
    fun acceptsAnEncryptedAckWithoutCrc() {
        val body = Crypto.aesEncrypt(key, ByteArray(0)) // one padding block, no CRC inside
        val header = Bytes.concat(Bytes.bytesOf(0xf5, 0, body.size, 0x00, 0x65, 0, 1, 0, 1, 0, 3))
        val dec = FrameDecoder().apply { key = this@ProtocolVectorsTest.key }
        val msg = dec.feed(Bytes.concat(header, body)).single()
        assertEquals(Ops.APP_NOTIFICATION_ACK, msg.op)
        assertEquals(0, msg.payload.size)
    }

    @Test
    fun decodesWatch3ProMusicButtons() {
        assertEquals("play", MusicButtons.decode(Bytes.bytesOf(1, 0)))
        assertEquals("prev", MusicButtons.decode(Bytes.bytesOf(2, 0)))
        assertEquals("next", MusicButtons.decode(Bytes.bytesOf(2, 1)))
        assertEquals("next", MusicButtons.decode(Bytes.bytesOf(3)))
        assertEquals("raw:0307", MusicButtons.decode(Bytes.bytesOf(3, 7, 9)))
        assertEquals(null, MusicButtons.decode(ByteArray(0)))
    }
}
