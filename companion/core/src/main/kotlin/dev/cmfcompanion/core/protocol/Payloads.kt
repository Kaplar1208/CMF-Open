package dev.cmfcompanion.core.protocol

import dev.cmfcompanion.core.protocol.Bytes.bytesOf
import dev.cmfcompanion.core.protocol.Bytes.clip
import dev.cmfcompanion.core.protocol.Bytes.concat
import dev.cmfcompanion.core.protocol.Bytes.fixed
import dev.cmfcompanion.core.protocol.Bytes.str
import dev.cmfcompanion.core.protocol.Bytes.u32be
import dev.cmfcompanion.core.protocol.Bytes.u8
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TimeZone

data class Contact(val name: String, val phone: String)

data class Battery(val level: Int, val charging: Boolean)

data class MusicInfo(val state: Int, val track: String, val artist: String)

data class NotificationInfo(val icon: Int, val title: String, val body: String)

data class ChunkRequest(val offset: Int, val length: Int)

data class DialInfo(val id: Long, val type: Int, val active: Boolean)

/** Payload builders/parsers, byte-compatible with web/src/lib/protocol/payloads.ts. */
object Payloads {
    val POLL: ByteArray = bytesOf(0xa5)

    const val NOTIFICATION_TITLE_MAX = 20
    const val NOTIFICATION_BODY_MAX = 128
    const val WEATHER_CITY_MAX = 32
    const val MUSIC_FIELD_MAX = 64
    const val CONTACT_NAME_MAX = 32
    const val CONTACT_PHONE_MAX = 25
    const val CONTACTS_MAX = 20

    object Icons {
        const val WHATSAPP = 8
        const val TELEGRAM = 12
        const val INSTAGRAM = 18
        const val GMAIL = 27
        const val GENERIC = 0xff
    }

    const val MUSIC_STOPPED = 0
    const val MUSIC_PAUSED = 1
    const val MUSIC_PLAYING = 2

    const val DIAL_CMD_LIST = 0x01
    const val DIAL_CMD_DELETE = 0x02
    const val DIAL_CMD_REORDER = 0x03

    private fun nowS(): Long = System.currentTimeMillis() / 1000

    private fun localOffsetS(): Int = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000

    private fun be(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.BIG_ENDIAN)

    fun timeSync(now: Long = nowS(), utcOffsetS: Int = localOffsetS()): ByteArray =
        be(8).putInt(now.toInt()).putInt(utcOffsetS * 1000).array()

    fun notification(title: String, body: String, icon: Int = Icons.GENERIC, `when`: Long = nowS()): ByteArray {
        val t = clip(title, NOTIFICATION_TITLE_MAX)
        return concat(bytesOf(icon and 0xff, 0), u32be(`when`), bytesOf(t.size), t, clip(body, NOTIFICATION_BODY_MAX))
    }

    fun parseNotification(p: ByteArray): NotificationInfo {
        val tlen = u8(p, 6)
        return NotificationInfo(u8(p, 0), str(p, 7, 7 + tlen), str(p, 7 + tlen))
    }

    fun musicInfo(track: String, artist: String, state: Int = MUSIC_PLAYING, volume: Int = 8, volumeMax: Int = 16) =
        concat(bytesOf(state, volume, volumeMax), fixed(track, MUSIC_FIELD_MAX), fixed(artist, MUSIC_FIELD_MAX))

    fun parseMusicInfo(p: ByteArray) = MusicInfo(u8(p, 0), str(p, 3, 67), str(p, 67, 131))

    fun contacts(entries: List<Contact>): ByteArray = concat(
        *entries.take(CONTACTS_MAX)
            .map { concat(fixed(it.name, CONTACT_NAME_MAX), fixed(it.phone, CONTACT_PHONE_MAX)) }
            .toTypedArray(),
    )

    fun parseContacts(p: ByteArray): List<Contact> =
        (0..p.size - 57 step 57).map { Contact(str(p, it, it + 32), str(p, it + 32, it + 57)) }

    private fun temp(c: Int) = (c + 100) and 0xff

    /** WEATHER_SET (FFFF:906B), 199 bytes. Only the city and temperature encoding are confirmed. */
    fun weather(city: String, tempC: Int = 20, condition: Int = 1): ByteArray {
        val day = bytesOf(condition, temp(tempC), temp(tempC - 3), temp(tempC + 3), 0, 0, 0, 0, 0)
        val days = concat(*Array(7) { day })
        val hours = concat(*Array(24) { bytesOf(condition, temp(tempC)) })
        val sunOne = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(6 * 3600).putInt(18 * 3600).array()
        val out = concat(days, hours, fixed(city, WEATHER_CITY_MAX), concat(*Array(7) { sunOne }))
        check(out.size == 199) { "weather payload must be 199 bytes" }
        return out
    }

    fun parseWeatherCity(p: ByteArray): String = str(p, 111, 143)

    fun parseBattery(p: ByteArray) = Battery(u8(p, 0), p.size > 1 && p[1].toInt() != 0)

    fun parseSerial(p: ByteArray): String = str(p, 1, 1 + u8(p, 0))

    fun parseFirmwareVersion(p: ByteArray): String =
        if (p.size >= 4) (0 until 4).joinToString(".") { u8(p, it).toString() }
        else p.joinToString("") { (it.toInt() and 0xff).toString(16) }

    fun photoDialInit(size: Int, style: Int = 0, x: Int = 56, y: Int = 77, color565: Int = 0xffff): ByteArray {
        val tail = be(8).putShort(style.toShort()).putShort(x.toShort()).putShort(y.toShort())
            .putShort(color565.toShort()).array()
        return concat(
            bytesOf(1), u32be(size.toLong()), bytesOf(0xff, 0xff, 0xff, 0xff, 1, 1, 1), tail,
            ByteArray(8) { 0xff.toByte() },
        )
    }

    fun chunkRequest(p: ByteArray) = ChunkRequest(Bytes.u32be(p, 0).toInt(), Bytes.u32be(p, 4).toInt())

    fun buildChunkRequest(offset: Int, length: Int, progress: Int = 0): ByteArray =
        concat(u32be(offset.toLong()), u32be(length.toLong()), bytesOf(progress))

    fun structuredDialInit(size: Int, oldDialId: Long): ByteArray =
        be(10).put(1).putInt(size).putInt(oldDialId.toInt()).put(1).array()

    fun dialList(): ByteArray = bytesOf(DIAL_CMD_LIST)

    fun dialDelete(dialId: Long): ByteArray = be(5).put(DIAL_CMD_DELETE.toByte()).putInt(dialId.toInt()).array()

    fun dialReorder(dialIds: List<Long>): ByteArray {
        val buf = be(2 + dialIds.size * 4).put(DIAL_CMD_REORDER.toByte()).put(dialIds.size.toByte())
        dialIds.forEach { buf.putInt(it.toInt()) }
        return buf.array()
    }

    fun parseDialList(p: ByteArray): List<DialInfo> {
        if (p.size < 2) return emptyList()
        val out = mutableListOf<DialInfo>()
        var offset = 2
        for (i in 0 until u8(p, 1)) {
            if (offset + 6 > p.size) break
            out += DialInfo(Bytes.u32be(p, offset), u8(p, offset + 4), u8(p, offset + 5) == 1)
            offset += 6
        }
        return out
    }
}
