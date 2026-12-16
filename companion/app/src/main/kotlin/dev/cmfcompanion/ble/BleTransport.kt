package dev.cmfcompanion.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import dev.cmfcompanion.core.transport.Channel
import dev.cmfcompanion.core.transport.Transport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.EnumMap
import java.util.UUID

/** GATT layout of the CMF watch (web/src/lib/transport/uuids.ts). */
object CmfGatt {
    private fun u(s: String): UUID = UUID.fromString(s)

    val SERVICE = mapOf(
        Channel.COMMAND to u("0000fff0-0000-1000-8000-00805f9b34fb"),
        Channel.SHELL to u("77d4e67c-2fe2-2334-0d35-9ccd078f529c"),
        Channel.DATA to u("02f00000-0000-0000-0000-00000000ffe0"),
    )
    val WRITE = mapOf(
        Channel.COMMAND to u("0000fff2-0000-1000-8000-00805f9b34fb"),
        Channel.SHELL to u("77d4ff01-2fe2-2334-0d35-9ccd078f529c"),
        Channel.DATA to u("02f00000-0000-0000-0000-00000000ffe1"),
    )
    val NOTIFY = mapOf(
        Channel.COMMAND to u("0000fff1-0000-1000-8000-00805f9b34fb"),
        Channel.SHELL to u("77d4ff02-2fe2-2334-0d35-9ccd078f529c"),
        Channel.DATA to u("02f00000-0000-0000-0000-00000000ffe2"),
    )
    val CCCD: UUID = u("00002902-0000-1000-8000-00805f9b34fb")
    const val NAME_PREFIX = "CMF Watch"
}

/**
 * Native GATT transport. One GATT operation runs at a time (Android drops overlapping ones);
 * writes go without response, as the web transports do. [disconnected] completes when the
 * link is lost or [disconnect] is called; a transport is single-use.
 */
@SuppressLint("MissingPermission") // The service checks BLUETOOTH_CONNECT before creating one.
class BleTransport(
    private val context: Context,
    private val address: String,
    override val name: String = CmfGatt.NAME_PREFIX,
) : Transport {
    override val id: String get() = address

    /** ATT MTU; Session subtracts the 3-byte ATT header itself. */
    @Volatile
    override var mtu: Int = DEFAULT_MTU
        private set

    val disconnected = CompletableDeferred<Unit>()

    var log: (String) -> Unit = {}

    private var handler: ((Channel, ByteArray) -> Unit)? = null
    private var gatt: BluetoothGatt? = null
    private val connected = CompletableDeferred<Unit>()
    private val ops = Mutex()

    @Volatile
    private var pending: CompletableDeferred<Int>? = null
    private val writeChars = EnumMap<Channel, BluetoothGattCharacteristic>(Channel::class.java)
    private val notifyChannels = HashMap<UUID, Channel>()

    override fun setNotifyHandler(handler: (Channel, ByteArray) -> Unit) {
        this.handler = handler
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connected.complete(Unit)
                return
            }
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                log("GATT disconnected (status $status)")
                connected.completeExceptionally(IOException("connection failed (GATT status $status)"))
                pending?.completeExceptionally(IOException("disconnected"))
                g.close()
                disconnected.complete(Unit)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            pending?.complete(status)
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) this@BleTransport.mtu = mtu
            pending?.complete(status)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            pending?.complete(status)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            pending?.complete(status)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            deliver(c, value)
        }

        @Deprecated("Called instead of the 3-argument version before Android 13")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) deliver(c, c.value ?: return)
        }
    }

    private fun deliver(c: BluetoothGattCharacteristic, value: ByteArray) {
        val channel = notifyChannels[c.uuid] ?: return
        handler?.invoke(channel, value)
    }

    /** Connects, discovers services, negotiates the MTU and subscribes to the three channels. */
    suspend fun connect(autoConnect: Boolean) {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?: throw IOException("no Bluetooth adapter")
        if (!adapter.isEnabled) throw IOException("Bluetooth is off")
        val device: BluetoothDevice = adapter.getRemoteDevice(address)
        val g = device.connectGatt(context, autoConnect, callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw IOException("connectGatt returned null")
        gatt = g
        try {
            // autoConnect waits for the watch to come in range, however long that takes.
            if (autoConnect) connected.await() else withTimeout(CONNECT_TIMEOUT_MS) { connected.await() }
            delay(300) // Some stacks drop a discovery started right on the connect callback.
            val discovered = op { g.discoverServices() }
            if (discovered != BluetoothGatt.GATT_SUCCESS) throw IOException("service discovery failed ($discovered)")
            if (runCatching { op { g.requestMtu(REQUEST_MTU) } }.getOrNull() != BluetoothGatt.GATT_SUCCESS) {
                log("MTU request failed; using $mtu")
            }
            for (channel in Channel.entries) subscribe(g, channel)
            log("ready, MTU $mtu, channels ${writeChars.keys}")
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    private suspend fun subscribe(g: BluetoothGatt, channel: Channel) {
        val service = g.getService(CmfGatt.SERVICE.getValue(channel))
        val write = service?.getCharacteristic(CmfGatt.WRITE.getValue(channel))
        val notify = service?.getCharacteristic(CmfGatt.NOTIFY.getValue(channel))
        if (write == null || notify == null) {
            if (channel == Channel.COMMAND) throw IOException("this device has no CMF command service")
            log("no ${channel.name.lowercase()} channel")
            return
        }
        writeChars[channel] = write
        notifyChannels[notify.uuid] = channel
        g.setCharacteristicNotification(notify, true)
        val cccd = notify.getDescriptor(CmfGatt.CCCD) ?: return
        val value = if (notify.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) {
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        } else {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        }
        val status = op {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = value
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
        }
        if (status != BluetoothGatt.GATT_SUCCESS && channel == Channel.COMMAND) {
            throw IOException("could not subscribe to the command channel ($status)")
        }
    }

    /** Runs one GATT operation and waits for its callback status. */
    private suspend fun op(timeoutMs: Long = OP_TIMEOUT_MS, start: () -> Boolean): Int = ops.withLock {
        val done = CompletableDeferred<Int>()
        pending = done
        try {
            if (!start()) throw IOException("GATT refused the operation")
            withTimeout(timeoutMs) { done.await() }
        } finally {
            pending = null
        }
    }

    override suspend fun write(channel: Channel, data: ByteArray) {
        val g = gatt ?: throw IOException("not connected")
        if (disconnected.isCompleted) throw IOException("disconnected")
        val c = writeChars[channel] ?: throw IOException("no ${channel.name.lowercase()} channel")
        val type = if (c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
        ops.withLock {
            val done = CompletableDeferred<Int>()
            pending = done
            try {
                var tries = 0
                while (!startWrite(g, c, data, type)) {
                    // The controller queue is full; it drains within a few connection intervals.
                    if (++tries > WRITE_RETRIES) throw IOException("GATT write kept failing")
                    delay(10)
                }
                // Android reports no-response writes once queued; don't stall if it doesn't.
                withTimeoutOrNull(WRITE_ACK_MS) { done.await() }
            } finally {
                pending = null
            }
        }
    }

    private fun startWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, data: ByteArray, type: Int): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(c, data, type) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            c.writeType = type
            @Suppress("DEPRECATION")
            c.value = data
            @Suppress("DEPRECATION")
            g.writeCharacteristic(c)
        }

    override suspend fun connect() = connect(autoConnect = false)

    override suspend fun disconnect() = close()

    fun close() {
        gatt?.let {
            it.disconnect()
            it.close()
        }
        gatt = null
        pending?.completeExceptionally(IOException("closed"))
        connected.completeExceptionally(IOException("closed"))
        disconnected.complete(Unit)
    }

    private companion object {
        const val DEFAULT_MTU = 185
        const val REQUEST_MTU = 247
        const val CONNECT_TIMEOUT_MS = 35_000L
        const val OP_TIMEOUT_MS = 10_000L
        const val WRITE_ACK_MS = 2_000L
        const val WRITE_RETRIES = 200
    }
}
