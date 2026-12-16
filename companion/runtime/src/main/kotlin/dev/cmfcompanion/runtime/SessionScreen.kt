package dev.cmfcompanion.runtime

import dev.cmfcompanion.core.Session
import dev.cmfcompanion.core.protocol.Contact
import dev.cmfcompanion.core.protocol.Payloads

/**
 * [AppScreen] over the watch session, as web/src/lib/apps/screen.ts: `status`, `ticker` and
 * `menu` are dropped when equal to the last value sent; `card` and `buzz` always go out.
 *
 * The app keeps running while the watch is away: with no session, status/ticker/menu are only
 * remembered (and cards/buzzes dropped), and [attach] sends the latest of each again.
 */
class SessionScreen : AppScreen {
    private var session: Session? = null
    private val last = mutableMapOf<String, Any>()
    private val sent = mutableMapOf<String, Any>()

    @Synchronized
    private fun current() = session

    /** Use [s] from now on (null: the watch is gone). Re-sends the remembered screen state. */
    suspend fun attach(s: Session?) {
        synchronized(this) {
            session = s
            sent.clear()
        }
        if (s == null) return
        val snapshot = synchronized(this) { last.toMap() }
        (snapshot["status"] as? Status)?.let { push("status", it) { st -> s.setMusic(st.l1, st.l2, st.state) } }
        (snapshot["ticker"] as? Ticker)?.let { push("ticker", it) { t -> s.setWeather(t.value, t.tempC) } }
        @Suppress("UNCHECKED_CAST")
        (snapshot["menu"] as? List<Contact>)?.let { push("menu", it) { m -> s.setContacts(m) } }
    }

    /** Forget everything, e.g. when another app starts. */
    @Synchronized
    fun clear() {
        last.clear()
        sent.clear()
    }

    private data class Status(val l1: String, val l2: String, val state: Int)
    private data class Ticker(val value: String, val tempC: Int)

    private suspend fun <T : Any> push(kind: String, value: T, send: suspend (T) -> Unit) {
        synchronized(this) {
            last[kind] = value
            if (sent[kind] == value) return
        }
        current() ?: return
        send(value)
        synchronized(this) { sent[kind] = value }
    }

    override suspend fun status(line1: String, line2: String, playing: Boolean) {
        val st = Status(line1, line2, if (playing) Payloads.MUSIC_PLAYING else Payloads.MUSIC_PAUSED)
        push("status", st) { current()?.setMusic(it.l1, it.l2, it.state) }
    }

    override suspend fun ticker(value: String, tempC: Int) =
        push("ticker", Ticker(value, tempC)) { current()?.setWeather(it.value, it.tempC) }

    override suspend fun menu(rows: List<Pair<String, String>>) =
        push("menu", rows.take(CONTACTS_MAX).map { Contact(it.first, it.second) }) { current()?.setContacts(it) }

    override suspend fun card(title: String, body: String) {
        current()?.notify(title, body)
    }

    override suspend fun buzz() {
        // As screen.ts: AT SETMOTOR=1 on the shell channel; failures are ignored.
        runCatching { current()?.shell("AT SETMOTOR=1", 2000) }
    }

    companion object {
        const val CONTACTS_MAX = 20
    }
}
