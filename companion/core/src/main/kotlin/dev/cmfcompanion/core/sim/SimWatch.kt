package dev.cmfcompanion.core.sim

import dev.cmfcompanion.core.hexToBytes
import dev.cmfcompanion.core.protocol.Bytes
import dev.cmfcompanion.core.protocol.Contact
import dev.cmfcompanion.core.protocol.Crypto
import dev.cmfcompanion.core.protocol.Frame
import dev.cmfcompanion.core.protocol.FrameDecoder
import dev.cmfcompanion.core.protocol.Message
import dev.cmfcompanion.core.protocol.MusicButtons
import dev.cmfcompanion.core.protocol.NotificationInfo
import dev.cmfcompanion.core.protocol.Op
import dev.cmfcompanion.core.protocol.Ops
import dev.cmfcompanion.core.protocol.Payloads
import dev.cmfcompanion.core.toHex
import dev.cmfcompanion.core.transport.Channel
import dev.cmfcompanion.core.transport.Transport
import dev.cmfcompanion.core.watchface.DialFormatError
import dev.cmfcompanion.core.watchface.PhotoDial
import dev.cmfcompanion.core.watchface.Rgba

/** What the simulated watch is showing. */
class SimDisplay {
    val notifications = mutableListOf<NotificationInfo>()
    var track = ""
    var artist = ""
    var playing = false
    var weatherCity = ""
    var weatherTemp = 0
    var contacts: List<Contact> = emptyList()
    var dial: Rgba? = null
    var buzzes = 0
}

/**
 * Simulated CMF Watch 3 Pro, port of web/src/lib/transport/sim.ts. It plays the watch side of
 * the real protocol, so everything the session sends is framed, encrypted and decoded.
 * Replies are delivered synchronously from [write], which keeps tests deterministic.
 * Buttons use the 2-byte codes verified on real hardware (see [MusicButtons]).
 */
class SimWatch : Transport {
    override val name = "CMF Watch 3 Pro-SIM0"
    override val id = "simulator"
    override val mtu = 247

    val display = SimDisplay()
    val secret: ByteArray = Bytes.randomBytes(16)
    val events = mutableListOf<String>()

    private var handler: ((Channel, ByteArray) -> Unit)? = null
    private var authkey: ByteArray? = null
    private var key: ByteArray? = null
    private val cmd = FrameDecoder(plaintextCrcOnWire = true)
    private val data = FrameDecoder(plaintextCrcOnWire = true)
    private var timeSynced = false
    private var upload: MutableList<ByteArray>? = null
    private var uploaded = 0
    private var uploadSize = 0

    override fun setNotifyHandler(handler: (Channel, ByteArray) -> Unit) {
        this.handler = handler
    }

    override suspend fun connect() {
        key = authkey
        timeSynced = false
        events += "connected"
    }

    override suspend fun disconnect() {
        events += "disconnected"
    }

    override suspend fun write(channel: Channel, data: ByteArray) {
        if (channel == Channel.SHELL) return shell(String(data, Charsets.UTF_8).trim())
        val dec = if (channel == Channel.COMMAND) cmd else this.data
        dec.key = key
        for (msg in dec.feed(data)) dispatch(msg)
    }

    /** The wearer pressing play/pause, prev or next (or "find_phone") on the watch. */
    fun press(button: String) {
        if (button == "find_phone") reply(Ops.FIND_PHONE, Bytes.bytesOf(1))
        else reply(Ops.MUSIC_BUTTON, MusicButtons.encode(button))
    }

    private fun reply(op: Op, payload: ByteArray = ByteArray(0)) {
        // Encode with the key current now, before dispatch() switches to the session key.
        for (f in Frame.encode(op, payload, key, mtu, omitPlaintextCrc = true)) handler?.invoke(Channel.COMMAND, f)
    }

    private fun shell(line: String) {
        val cmd = line.replace(Regex("^AT", RegexOption.IGNORE_CASE), "").trim().uppercase()
        val out = when {
            cmd == "GETSECRET" -> "GETSECRET:${secret.toHex().uppercase()},OK"
            cmd == "GETVERSION" -> "GETVERSION:1.0.0.77,OK"
            cmd == "GETBATLV" -> "GETBATLV:3921mv,OK"
            cmd.startsWith("SETMOTOR") -> {
                display.buzzes++
                events += "bzzz (motor)"
                "SETMOTOR,OK"
            }
            else -> "$cmd,ERROR"
        }
        handler?.invoke(Channel.SHELL, Bytes.utf8(out))
    }

    private fun dispatch(msg: Message) {
        val p = msg.payload
        val d = display
        when (msg.op) {
            Ops.AUTH_PAIR_REQUEST -> {
                val rnd1 = p.copyOf(16)
                if (!p.copyOfRange(16, 48).contentEquals(Crypto.sign(rnd1, secret))) return reply(Ops.AUTH_FAILED)
                val rnd2 = Bytes.randomBytes(16)
                reply(Ops.AUTH_PAIR_REPLY, Bytes.concat(rnd2, Crypto.sign(rnd2, secret)))
                authkey = Crypto.deriveAuthkey(rnd1, rnd2, secret)
                key = authkey
            }
            Ops.AUTH_PHONE_NAME -> reply(Ops.AUTH_WATCH_MAC, "D0C0FFEE5485".hexToBytes())
            Ops.AUTH_NONCE_REQUEST -> {
                val ak = authkey ?: return reply(Ops.AUTH_FAILED)
                val nonce = Bytes.randomBytes(16)
                reply(Ops.AUTH_NONCE_REPLY, nonce)
                key = Crypto.deriveSessionKey(nonce, ak)
            }
            Ops.AUTH_CONFIRM_REQUEST -> {
                reply(Ops.AUTH_CONFIRM_REPLY, Bytes.bytesOf(1))
                events += "authenticated"
            }
            Ops.TIME -> timeSynced = true
            Ops.BATTERY, Ops.SERIAL_NUMBER_GET -> if (timeSynced) {
                if (msg.op == Ops.BATTERY) reply(Ops.BATTERY, Bytes.bytesOf(87, 0))
                else reply(Ops.SERIAL_NUMBER_RET, Bytes.concat(Bytes.bytesOf(6), Bytes.utf8("SIM001")))
            }
            Ops.FIRMWARE_VERSION_GET -> reply(Ops.FIRMWARE_VERSION_RET, Bytes.bytesOf(1, 0, 0, 77))
            Ops.APP_NOTIFICATION -> {
                val n = Payloads.parseNotification(p)
                d.notifications.add(0, n)
                d.buzzes++
                events += "notification [${n.title}] ${n.body}"
                reply(Ops.APP_NOTIFICATION_ACK)
            }
            Ops.FIND_WATCH -> {
                d.buzzes++
                events += "ringing (find watch)"
                reply(Ops.FIND_WATCH_ACK)
            }
            Ops.MUSIC_INFO_SET -> {
                val m = Payloads.parseMusicInfo(p)
                d.track = m.track
                d.artist = m.artist
                d.playing = m.state == Payloads.MUSIC_PLAYING
                reply(Ops.MUSIC_INFO_ACK)
            }
            Ops.WEATHER_SET -> {
                d.weatherCity = Payloads.parseWeatherCity(p)
                d.weatherTemp = (p[1].toInt() and 0xff) - 100
            }
            Ops.CONTACTS_SET -> {
                d.contacts = Payloads.parseContacts(p)
                reply(Ops.CONTACTS_ACK)
            }
            Ops.WF_INIT1_REQUEST -> reply(Ops.WF_INIT1_REPLY, Bytes.bytesOf(1))
            Ops.WF_INIT2_PHOTO_REQUEST -> {
                uploadSize = Bytes.u32be(p, 1).toInt()
                upload = mutableListOf()
                uploaded = 0
                reply(Ops.WF_INIT2_PHOTO_REPLY, Bytes.bytesOf(1))
                requestChunk()
            }
            Ops.WF_CHUNK_WRITE -> upload?.let {
                it += p
                uploaded += p.size
                requestChunk()
            }
            else -> events += "ignored ${msg.op}"
        }
    }

    private fun requestChunk() {
        val offset = uploaded
        if (offset >= uploadSize) return finishUpload()
        val length = minOf(CHUNK, uploadSize - offset)
        reply(Ops.WF_CHUNK_REQUEST, Payloads.buildChunkRequest(offset, length, (offset.toLong() * 100 / uploadSize).toInt()))
    }

    private fun finishUpload() {
        val blob = Bytes.concat(*(upload ?: mutableListOf()).toTypedArray())
        upload = null
        try {
            display.dial = PhotoDial.parse(blob).first
            events += "watchface installed (${blob.size} bytes)"
            reply(Ops.WF_FINISH_REQUEST, Bytes.bytesOf(1))
        } catch (e: DialFormatError) {
            events += "watchface rejected: ${e.message}"
            reply(Ops.WF_FINISH_REQUEST, Bytes.bytesOf(0x0a))
        }
    }

    private companion object {
        const val CHUNK = 4096
    }
}
