package dev.cmfcompanion

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.core.content.ContextCompat
import dev.cmfcompanion.apps.AppManager
import dev.cmfcompanion.ui.CompanionRoot
import dev.cmfcompanion.ui.WatchActions
import dev.cmfcompanion.watch.Link
import dev.cmfcompanion.watch.WatchAssociation
import dev.cmfcompanion.watch.WatchHub
import dev.cmfcompanion.watch.WatchService
import dev.cmfcompanion.watch.WatchStore

class MainActivity : ComponentActivity() {
    private lateinit var store: WatchStore
    private var onScript: ((String) -> Unit)? = null

    private val scriptPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val cb = onScript
        onScript = null
        if (uri == null || cb == null) return@registerForActivityResult
        val text = runCatching { contentResolver.openInputStream(uri)!!.use { String(it.readBytes(), Charsets.UTF_8) } }
        text.onSuccess(cb).onFailure { WatchHub.log("could not read the app file: ${it.message}") }
    }

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        WatchHub.log("permissions: ${granted.entries.joinToString { "${it.key.substringAfterLast('.')}=${it.value}" }}")
        if (store.enabled && store.address != null) WatchService.start(this)
    }

    private val picker = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        // Before Android 13 the chosen device only comes back here.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            WatchAssociation.addressFromResult(result.data)?.let { (mac, name) -> onAssociated(mac, name) }
                ?: WatchHub.log("pairing picker closed")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = WatchStore(this)
        AppManager.init(this)
        dev.cmfcompanion.faces.FaceManager.init(this)
        WatchHub.update { it.copy(address = store.address, name = store.name) }
        requestRuntimePermissions()
        if (store.enabled && store.address != null && hasConnectPermission()) WatchService.start(this)

        val actions = WatchActions(
            pair = ::startPairing,
            connect = {
                store.enabled = true
                WatchService.start(this)
            },
            disconnect = { WatchService.stop(this) },
            forget = ::forget,
            resetProbe = { WatchService.start(this, WatchService.ACTION_RESET_PROBE) },
            batterySettings = ::openBatterySettings,
            autostartSettings = ::openAutostartSettings,
            appSettings = ::openAppSettings,
        )
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                CompanionRoot(actions, batteryExempt = { isIgnoringBatteryOptimizations() }, pickScript = { cb ->
                    onScript = cb
                    scriptPicker.launch(arrayOf("text/javascript", "application/javascript", "application/x-javascript", "text/plain", "application/octet-stream"))
                })
            }
        }
    }

    private fun hasConnectPermission() = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
        android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun requestRuntimePermissions() {
        val wanted = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
                add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { ContextCompat.checkSelfPermission(this, it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
        if (wanted.isNotEmpty()) permissions.launch(wanted.toTypedArray())
    }

    private fun startPairing() {
        if (!hasConnectPermission()) return requestRuntimePermissions()
        WatchHub.log("opening the pairing picker")
        WatchAssociation.request(
            this,
            ContextCompat.getMainExecutor(this),
            launch = { picker.launch(IntentSenderRequest.Builder(it).build()) },
            onAssociated = ::onAssociated,
            onError = { WatchHub.log("pairing: $it") },
        )
    }

    private fun onAssociated(address: String, name: String?) {
        WatchHub.log("associated with $address (${name ?: "no name"})")
        if (store.address != address) store.clearAuthkey()
        store.address = address
        store.name = name ?: "CMF Watch"
        store.enabled = true
        WatchHub.update { it.copy(address = address, name = store.name, link = Link.IDLE) }
        WatchAssociation.observePresence(this, address)
        WatchService.start(this)
    }

    private fun forget() {
        val address = store.address
        WatchService.stop(this)
        if (address != null) WatchAssociation.disassociate(this, address)
        store.forget()
        WatchHub.update { it.copy(address = null, name = null, link = Link.IDLE, battery = null, firmware = null) }
        WatchHub.log("watch forgotten")
    }

    private fun isIgnoringBatteryOptimizations(): Boolean =
        getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    @SuppressLint("BatteryLife") // Sideloaded companion app; the user chooses in the system dialog.
    private fun openBatterySettings() {
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        tryStart(direct) || tryStart(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }

    /** HyperOS/MIUI keeps "autostart" in its own security app; there is no public API for it. */
    private fun openAutostartSettings() {
        val miui = Intent().setComponent(
            ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
        )
        tryStart(miui) || openAppSettings()
    }

    private fun openAppSettings(): Boolean =
        tryStart(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))

    private fun tryStart(intent: Intent): Boolean = try {
        startActivity(intent)
        true
    } catch (e: ActivityNotFoundException) {
        false
    } catch (e: SecurityException) {
        false
    }
}
