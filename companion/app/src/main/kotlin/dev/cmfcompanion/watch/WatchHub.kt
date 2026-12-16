package dev.cmfcompanion.watch

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class Link { IDLE, CONNECTING, AWAITING_ACCEPT, CONNECTED, RETRYING, KEY_REJECTED }

data class WatchState(
    val link: Link = Link.IDLE,
    val address: String? = null,
    val name: String? = null,
    val battery: Int? = null,
    val firmware: String? = null,
    val lastButton: String? = null,
    val detail: String = "",
    val probe: ProbeSnapshot = ProbeSnapshot(),
)

/** Process-wide link state, written by [WatchService] and observed by the UI. */
object WatchHub {
    const val TAG = "CMFCompanion"

    private val _state = MutableStateFlow(WatchState())
    val state: StateFlow<WatchState> = _state

    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log

    private val time = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun update(fn: (WatchState) -> WatchState) = _state.update(fn)

    /** Logs to logcat (tag [TAG], for adb) and to the in-app log (last 200 lines). */
    fun log(text: String) {
        Log.i(TAG, text)
        val line = "${time.format(Date())} $text"
        _log.update { (it + line).takeLast(200) }
    }
}
