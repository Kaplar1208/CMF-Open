package dev.cmfcompanion.watch

import android.annotation.SuppressLint
import android.bluetooth.le.ScanResult
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import android.companion.ObservingDevicePresenceRequest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.os.Build
import androidx.annotation.RequiresApi
import java.util.concurrent.Executor
import java.util.regex.Pattern

/**
 * CompanionDeviceManager association. Associating the watch gives the app the companion
 * privileges declared in the manifest: run in background (battery-optimisation exemption),
 * start foreground services from background, and presence callbacks when the watch is near.
 */
object WatchAssociation {
    private fun cdm(context: Context): CompanionDeviceManager =
        context.getSystemService(CompanionDeviceManager::class.java)

    /** MAC addresses (upper case) the app is already associated with. */
    fun associatedAddresses(context: Context): List<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            cdm(context).myAssociations.mapNotNull { it.deviceMacAddress?.toString()?.uppercase() }
        } else {
            @Suppress("DEPRECATION")
            cdm(context).associations.map { it.uppercase() }
        }

    /**
     * Shows the system picker for CMF watches. [launch] must start the IntentSender for result;
     * on Android 13+ [onAssociated] also fires directly with the chosen address.
     */
    fun request(
        context: Context,
        executor: Executor,
        launch: (IntentSender) -> Unit,
        onAssociated: (address: String, name: String?) -> Unit,
        onError: (String) -> Unit,
    ) {
        val filter = BluetoothLeDeviceFilter.Builder()
            .setNamePattern(Pattern.compile(Pattern.quote(dev.cmfcompanion.ble.CmfGatt.NAME_PREFIX) + ".*"))
            .build()
        val request = AssociationRequest.Builder().addDeviceFilter(filter).setSingleDevice(false).build()
        val callback = object : CompanionDeviceManager.Callback() {
            override fun onAssociationPending(intentSender: IntentSender) = launch(intentSender)

            @Deprecated("Pre-Android 13 name of onAssociationPending")
            override fun onDeviceFound(intentSender: IntentSender) = launch(intentSender)

            override fun onAssociationCreated(info: AssociationInfo) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val mac = info.deviceMacAddress?.toString()?.uppercase() ?: return onError("association without address")
                    onAssociated(mac, info.displayName?.toString())
                }
            }

            override fun onFailure(error: CharSequence?) = onError(error?.toString() ?: "association failed")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            cdm(context).associate(request, executor, callback)
        } else {
            @Suppress("DEPRECATION")
            cdm(context).associate(request, callback, null)
        }
    }

    /** Reads the picked device from the picker result (needed before Android 13). */
    @SuppressLint("MissingPermission")
    fun addressFromResult(data: Intent?): Pair<String, String?>? {
        @Suppress("DEPRECATION")
        val result: Any = data?.getParcelableExtra(CompanionDeviceManager.EXTRA_DEVICE) ?: return null
        return when (result) {
            is ScanResult -> result.device.address.uppercase() to result.scanRecord?.deviceName
            is android.bluetooth.BluetoothDevice -> result.address.uppercase() to null
            else -> null
        }
    }

    /** Asks the system to tell [WatchPresenceService] when the watch comes and goes. */
    fun observePresence(context: Context, address: String) {
        runCatching {
            when {
                Build.VERSION.SDK_INT >= 36 -> {
                    val id = cdm(context).myAssociations
                        .firstOrNull { it.deviceMacAddress?.toString().equals(address, ignoreCase = true) }?.id
                        ?: return
                    cdm(context).startObservingDevicePresence(
                        ObservingDevicePresenceRequest.Builder().setAssociationId(id).build(),
                    )
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                    @Suppress("DEPRECATION")
                    cdm(context).startObservingDevicePresence(address)
                }
            }
        }.onSuccess { WatchHub.log("observing presence of $address") }
            .onFailure { WatchHub.log("presence observation unavailable: ${it.message}") }
    }

    fun disassociate(context: Context, address: String) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                cdm(context).myAssociations
                    .filter { it.deviceMacAddress?.toString().equals(address, ignoreCase = true) }
                    .forEach { cdm(context).disassociate(it.id) }
            } else {
                @Suppress("DEPRECATION")
                cdm(context).disassociate(address)
            }
        }
    }
}

/** Woken by the system when the associated watch appears; restarts the link. */
@RequiresApi(Build.VERSION_CODES.S)
class WatchPresenceService : CompanionDeviceService() {
    private fun appeared(what: String) {
        WatchHub.log("presence: $what appeared")
        val store = WatchStore(this)
        if (store.enabled && store.address != null) WatchService.start(this)
    }

    @Deprecated("Android 12 form")
    override fun onDeviceAppeared(address: String) = appeared(address)

    @Deprecated("Android 13-15 form")
    override fun onDeviceAppeared(info: AssociationInfo) = appeared(info.deviceMacAddress.toString())

    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        if (Build.VERSION.SDK_INT >= 36 && event.event == DevicePresenceEvent.EVENT_BLE_APPEARED) {
            appeared("association ${event.associationId}")
        }
    }
}

/** Restarts the link after a reboot or an app update. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val store = WatchStore(context)
        if (store.enabled && store.address != null) {
            WatchHub.log("${intent.action}: starting service")
            WatchService.start(context)
        }
    }
}
