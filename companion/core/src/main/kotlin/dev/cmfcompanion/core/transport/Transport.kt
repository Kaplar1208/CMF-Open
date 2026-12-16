package dev.cmfcompanion.core.transport

/** The three GATT channels the watch exposes (see web/src/lib/transport/uuids.ts). */
enum class Channel { COMMAND, SHELL, DATA }

/** Byte transport to one watch: BLE on the phone, [SimWatch] in tests. */
interface Transport {
    val name: String
    val id: String
    val mtu: Int

    /** Called for every notification, possibly on a background thread. */
    fun setNotifyHandler(handler: (Channel, ByteArray) -> Unit)

    suspend fun connect()

    suspend fun disconnect()

    suspend fun write(channel: Channel, data: ByteArray)
}
