package dev.cmfcompanion.core

import dev.cmfcompanion.core.protocol.Bytes
import dev.cmfcompanion.core.protocol.Contact
import dev.cmfcompanion.core.protocol.Crypto
import dev.cmfcompanion.core.protocol.DialInfo
import dev.cmfcompanion.core.protocol.Frame
import dev.cmfcompanion.core.protocol.FrameDecoder
import dev.cmfcompanion.core.protocol.FrameError
import dev.cmfcompanion.core.protocol.Message
import dev.cmfcompanion.core.protocol.Op
import dev.cmfcompanion.core.protocol.Ops
import dev.cmfcompanion.core.protocol.Payloads
import dev.cmfcompanion.core.transport.Channel
import dev.cmfcompanion.core.transport.Transport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArraySet

class AuthError(message: String) : Exception(message)

/** No reply arrived in time. A plain exception, so callers can catch it without swallowing cancellation. */
class WatchTimeoutException(message: String) : Exception(message)

/**
 * An authenticated, encrypted session with one watch. Port of web/src/lib/session.ts.
 *
 * Replies are matched to requests by opcode only (the protocol has no request ids): the first
 * waiter that wants an incoming opcode gets it, anything else goes to [onMessage] listeners.
 * Notifications may arrive on any thread.
 */
class Session(val transport: Transport, private val timeoutMs: Long = 8000) {
    var authkey: ByteArray? = null
        private set

    /** `->` sent, `<-` received, `!!` problem, `..` raw bytes. */
    var log: (dir: String, text: String) -> Unit = { _, _ -> }

    /** Called when the watch shows its pairing prompt and waits for the wearer. */
    var onPrompt: (() -> Unit)? = null

    private class Waiter(val wanted: List<Op>) {
        val result = CompletableDeferred<Message>()
    }

    private val lock = Any()

    @Volatile
    private var key: ByteArray? = null
    private val decoder = FrameDecoder()
    private val waiters = mutableListOf<Waiter>()
    private val listeners = CopyOnWriteArraySet<(Message) -> Unit>()
    private val shellBuf = StringBuilder()
    private var shellWaiter: CompletableDeferred<String>? = null

    init {
        transport.setNotifyHandler(::onNotify)
    }

    private fun setKey(k: ByteArray?) {
        key = k
        decoder.key = k
    }

    /** Subscribes to unsolicited messages (e.g. MUSIC_BUTTON). Returns an unsubscribe function. */
    fun onMessage(fn: (Message) -> Unit): () -> Unit {
        listeners += fn
        return { listeners -= fn }
    }

    private fun onNotify(channel: Channel, data: ByteArray) {
        if (channel == Channel.SHELL) {
            val done = synchronized(lock) {
                shellBuf.append(String(data, Charsets.UTF_8))
                val w = shellWaiter
                if (w != null && SHELL_END.containsMatchIn(shellBuf)) {
                    shellWaiter = null
                    val text = shellBuf.toString().trim()
                    shellBuf.setLength(0)
                    w to text
                } else null
            }
            done?.let { (w, text) -> w.complete(text) }
            return
        }
        val preview = data.copyOf(minOf(48, data.size)).toHex()
        log("..", "raw ${channel.name.lowercase()} ${data.size}B $preview${if (data.size > 48) "…" else ""}")
        val messages = try {
            decoder.feed(data)
        } catch (e: FrameError) {
            log("!!", "dropping bad frame: ${e.message}")
            return
        }
        for (msg in messages) {
            log("<-", msg.op.toString())
            val waiter = synchronized(lock) {
                val i = waiters.indexOfFirst { msg.op in it.wanted }
                if (i >= 0) waiters.removeAt(i) else null
            }
            if (waiter != null) waiter.result.complete(msg) else listeners.forEach { it(msg) }
        }
    }

    private fun register(wanted: List<Op>): Waiter = Waiter(wanted).also { synchronized(lock) { waiters += it } }

    private fun unregister(w: Waiter) = synchronized(lock) { waiters.remove(w) }

    private suspend fun await(w: Waiter, timeout: Long): Message = try {
        withTimeout(timeout) { w.result.await() }
    } catch (e: TimeoutCancellationException) {
        throw WatchTimeoutException("no ${w.wanted.joinToString("/")} reply")
    } finally {
        unregister(w)
    }

    /** Waits for the next message with one of the [wanted] opcodes. */
    suspend fun expect(wanted: List<Op>, timeout: Long = timeoutMs): Message = await(register(wanted), timeout)

    suspend fun send(op: Op, payload: ByteArray = ByteArray(0), channel: Channel = Channel.COMMAND) {
        log("->", op.toString())
        for (chunk in Frame.encode(op, payload, key, transport.mtu)) transport.write(channel, chunk)
    }

    suspend fun request(
        op: Op,
        payload: ByteArray,
        reply: List<Op>,
        timeout: Long = timeoutMs,
        channel: Channel = Channel.COMMAND,
    ): Message {
        val w = register(reply)
        try {
            send(op, payload, channel)
        } catch (e: Throwable) {
            // A waiter left behind would swallow the reply meant for the next request.
            unregister(w)
            throw e
        }
        return await(w, timeout)
    }

    /** Sends an AT command on the shell channel and returns the reply text (ends in OK or ERROR). */
    suspend fun shell(command: String, timeout: Long = timeoutMs): String {
        val line = if (command.uppercase().startsWith("AT")) command else "AT $command"
        val w = CompletableDeferred<String>()
        synchronized(lock) {
            shellBuf.setLength(0)
            shellWaiter = w
        }
        try {
            transport.write(Channel.SHELL, Bytes.utf8("$line\r\n"))
            return withTimeout(timeout) { w.await() }
        } catch (e: TimeoutCancellationException) {
            throw WatchTimeoutException("no reply to $line")
        } finally {
            synchronized(lock) { if (shellWaiter === w) shellWaiter = null }
        }
    }

    /**
     * First-time pairing via the factory AT shell secret. Returns the auth key to persist.
     * [onKey] fires as soon as the key is negotiated: the watch has stored it by then, so it
     * is worth keeping even if the login that follows fails.
     */
    suspend fun pair(secret: ByteArray? = null, onKey: ((ByteArray) -> Unit)? = null): ByteArray {
        val s = secret ?: run {
            val reply = shell("AT GETSECRET")
            val m = Regex("GETSECRET:([0-9A-Fa-f]{32})").find(reply)
                ?: throw AuthError("unexpected GETSECRET reply: $reply")
            m.groupValues[1].hexToBytes()
        }
        setKey(null)
        val rnd1 = Bytes.randomBytes(16)
        val msg = request(
            Ops.AUTH_PAIR_REQUEST,
            Bytes.concat(rnd1, Crypto.sign(rnd1, s)),
            listOf(Ops.AUTH_PAIR_REPLY, Ops.AUTH_FAILED),
        )
        if (msg.op == Ops.AUTH_FAILED || msg.payload.size < 48) throw AuthError("watch rejected pairing")
        val rnd2 = msg.payload.copyOf(16)
        if (!msg.payload.copyOfRange(16, 48).contentEquals(Crypto.sign(rnd2, s))) {
            throw AuthError("watch signature mismatch (wrong secret?)")
        }
        val newKey = Crypto.deriveAuthkey(rnd1, rnd2, s)
        onKey?.invoke(newKey)
        // The watch now shows a pairing prompt and only answers once the wearer accepts it.
        onPrompt?.invoke()
        login(newKey, helloTimeout = 60_000)
        return newKey
    }

    /** Reconnects with a stored auth key, then sends the time (the watch ignores queries until then). */
    suspend fun login(authkey: ByteArray, phoneName: String = "CMF App Store", helloTimeout: Long = timeoutMs * 3 / 2) {
        this.authkey = authkey
        setKey(authkey)
        val hello = Bytes.concat(Payloads.POLL, Bytes.utf8(phoneName))
        val helloReply = listOf(Ops.AUTH_WATCH_MAC, Ops.AUTH_FAILED)
        val mac = try {
            request(Ops.AUTH_PHONE_NAME, hello, helloReply, helloTimeout)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("!!", "no reply to AUTH_PHONE_NAME, retrying once")
            request(Ops.AUTH_PHONE_NAME, hello, helloReply, timeoutMs * 3 / 2)
        }
        if (mac.op == Ops.AUTH_FAILED) throw AuthError("watch rejected the auth key")
        val nonce = request(Ops.AUTH_NONCE_REQUEST, Payloads.POLL, listOf(Ops.AUTH_NONCE_REPLY, Ops.AUTH_FAILED))
        if (nonce.op == Ops.AUTH_FAILED) throw AuthError("watch rejected the stored auth key")
        setKey(Crypto.deriveSessionKey(nonce.payload, authkey))
        val ok = request(Ops.AUTH_CONFIRM_REQUEST, Payloads.POLL, listOf(Ops.AUTH_CONFIRM_REPLY, Ops.AUTH_FAILED))
        if (ok.op == Ops.AUTH_FAILED) throw AuthError("session confirmation failed")
        syncTime()
    }

    suspend fun syncTime() = send(Ops.TIME, Payloads.timeSync())

    suspend fun firmwareVersion(): String =
        Payloads.parseFirmwareVersion(request(Ops.FIRMWARE_VERSION_GET, Payloads.POLL, listOf(Ops.FIRMWARE_VERSION_RET)).payload)

    suspend fun serialNumber(): String =
        Payloads.parseSerial(request(Ops.SERIAL_NUMBER_GET, Payloads.POLL, listOf(Ops.SERIAL_NUMBER_RET)).payload)

    suspend fun battery() = Payloads.parseBattery(request(Ops.BATTERY, Payloads.POLL, listOf(Ops.BATTERY)).payload)

    suspend fun notify(title: String, body: String, icon: Int = Payloads.Icons.GENERIC) =
        send(Ops.APP_NOTIFICATION, Payloads.notification(title, body, icon))

    suspend fun findWatch() = send(Ops.FIND_WATCH, Bytes.bytesOf(1))

    suspend fun setMusic(track: String, artist: String, state: Int = Payloads.MUSIC_PLAYING) =
        send(Ops.MUSIC_INFO_SET, Payloads.musicInfo(track, artist, state))

    suspend fun setWeather(city: String, tempC: Int = 20) = send(Ops.WEATHER_SET, Payloads.weather(city, tempC))

    suspend fun setContacts(entries: List<Contact>) = send(Ops.CONTACTS_SET, Payloads.contacts(entries))

    /** Uploads a photo watchface container. Returns true if the watch activated it. */
    suspend fun uploadPhotoDial(
        blob: ByteArray,
        style: Int = 0,
        x: Int = 56,
        y: Int = 77,
        color565: Int = 0xffff,
        progress: ((done: Int, total: Int) -> Unit)? = null,
    ): Boolean = transferDial(
        blob,
        Ops.WF_INIT2_PHOTO_REQUEST,
        Payloads.photoDialInit(blob.size, style, x, y, color565),
        Ops.WF_INIT2_PHOTO_REPLY,
        "watch rejected the watchface header",
        progress,
    )

    /** Uploads a structured dial, replacing the installed dial [oldDialId] (see [listDials]). */
    suspend fun uploadStructuredDial(
        blob: ByteArray,
        oldDialId: Long,
        progress: ((done: Int, total: Int) -> Unit)? = null,
    ): Boolean = transferDial(
        blob,
        Ops.WF_INIT2_STRUCTURED_REQUEST,
        Payloads.structuredDialInit(blob.size, oldDialId),
        Ops.WF_INIT2_STRUCTURED_REPLY,
        "watch rejected the structured dial header",
        progress,
    )

    // Watchface transfer uses the data GATT service, not command. The watch pulls chunks.
    private suspend fun transferDial(
        blob: ByteArray,
        init2: Op,
        init2Payload: ByteArray,
        init2Reply: Op,
        rejected: String,
        progress: ((Int, Int) -> Unit)?,
    ): Boolean {
        val data = Channel.DATA
        val init1 = request(Ops.WF_INIT1_REQUEST, Payloads.POLL, listOf(Ops.WF_INIT1_REPLY), timeoutMs * 2, data)
        if (init1.payload.firstOrNull()?.toInt() != 1) throw IllegalStateException("watch refused the watchface transfer")
        val wantNext = listOf(Ops.WF_CHUNK_REQUEST, Ops.WF_FINISH_REQUEST)
        var pending = register(wantNext)
        try {
            val init = request(init2, init2Payload, listOf(init2Reply), timeoutMs * 2, data)
            if (init.payload.firstOrNull()?.toInt() != 1) throw IllegalStateException(rejected)
            while (true) {
                val msg = await(pending, timeoutMs * 4)
                if (msg.op == Ops.WF_FINISH_REQUEST) {
                    send(Ops.WF_FINISH_ACK, Payloads.POLL, data)
                    return msg.payload.firstOrNull()?.toInt() == 1
                }
                val (offset, length) = Payloads.chunkRequest(msg.payload)
                pending = register(wantNext)
                val end = minOf(offset + length, blob.size)
                send(Ops.WF_CHUNK_WRITE, blob.copyOfRange(offset, end), data)
                progress?.invoke(end, blob.size)
            }
        } finally {
            unregister(pending)
        }
    }

    suspend fun listDials(): List<DialInfo> =
        Payloads.parseDialList(request(Ops.DIAL_COMMAND, Payloads.dialList(), listOf(Ops.DIAL_COMMAND_REPLY)).payload)

    suspend fun deleteDial(dialId: Long): Boolean =
        request(Ops.DIAL_COMMAND, Payloads.dialDelete(dialId), listOf(Ops.DIAL_COMMAND_REPLY)).payload.firstOrNull()?.toInt() == 1

    suspend fun reorderDials(dialIds: List<Long>): Boolean =
        request(Ops.DIAL_COMMAND, Payloads.dialReorder(dialIds), listOf(Ops.DIAL_COMMAND_REPLY)).payload.firstOrNull()?.toInt() == 1

    /** Battery voltage in mV (AT GETBATLV). */
    suspend fun batteryVoltage(): Int = atInt("AT GETBATLV", Regex("BATLV:(\\d+)"))

    /** NTC thermistor temperature in 0.01 °C (AT GETNTCTEMP). */
    suspend fun ntcTemperature(): Int = atInt("AT GETNTCTEMP", Regex("NTCTEMP:(\\d+)"))

    /** Vibrates the motor; duration 0-255 (units unknown, likely ~10 ms). */
    suspend fun vibrate(duration: Int = 50) {
        shell("AT SETMOTOR${duration.coerceIn(0, 255)}")
    }

    private suspend fun atInt(command: String, pattern: Regex): Int {
        val reply = shell(command)
        val m = pattern.find(reply) ?: throw IllegalStateException("unexpected reply to $command: $reply")
        return m.groupValues[1].toInt()
    }

    private companion object {
        val SHELL_END = Regex("(OK|ERROR)\\s*$")
    }
}
