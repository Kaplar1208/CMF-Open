package dev.cmfcompanion.core.protocol

import dev.cmfcompanion.core.toHex

/**
 * Decodes a MUSIC_BUTTON (FFFF:A05D) payload into a button name, as web/src/lib/apps/buttons.ts.
 *
 * Verified on a CMF Watch 3 Pro: 2-byte payloads, `01 00` = play/pause (one toggle button),
 * `02 00` = previous, `02 01` = next. One-byte payloads use the older cmfkit simulator map.
 */
object MusicButtons {
    const val PLAY = "play"
    const val PREV = "prev"
    const val NEXT = "next"

    private val LEGACY = mapOf(1 to "play", 2 to "pause", 3 to "next", 4 to "prev", 5 to "vol_up", 6 to "vol_down")

    /** Button name, `raw:<hex>` for an unknown code, or null for an empty payload. */
    fun decode(payload: ByteArray): String? {
        if (payload.isEmpty()) return null
        val kind = payload[0].toInt() and 0xff
        if (payload.size == 1) return LEGACY[kind] ?: "raw:${payload.toHex()}"
        val dir = payload[1].toInt() and 0xff
        return when {
            kind == 1 -> PLAY
            kind == 2 && dir == 0 -> PREV
            kind == 2 && dir == 1 -> NEXT
            else -> "raw:${payload.copyOf(2).toHex()}"
        }
    }

    /** The payload a Watch 3 Pro sends for [name]; used by the simulator. */
    fun encode(name: String): ByteArray = when (name) {
        PLAY -> Bytes.bytesOf(1, 0)
        PREV -> Bytes.bytesOf(2, 0)
        NEXT -> Bytes.bytesOf(2, 1)
        else -> throw IllegalArgumentException("unknown button $name")
    }
}
