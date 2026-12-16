package dev.cmfcompanion.watch

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.cmfcompanion.MainActivity
import dev.cmfcompanion.R
import dev.cmfcompanion.apps.AppManager
import dev.cmfcompanion.faces.FaceManager
import dev.cmfcompanion.ble.BleTransport
import dev.cmfcompanion.core.AuthError
import dev.cmfcompanion.core.Session
import dev.cmfcompanion.core.toHex
import dev.cmfcompanion.core.protocol.Message
import dev.cmfcompanion.core.protocol.MusicButtons
import dev.cmfcompanion.core.protocol.Ops
import dev.cmfcompanion.core.protocol.Payloads
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Keeps the watch connected in the main process, which HyperOS does not freeze while a
 * foreground service runs (the WebView renderer it does freeze; see DESIGN.md §2).
 *
 * Watch buttons go to the running JS app ([AppManager]). With no app running, the phase-2 probe
 * shows its counters on the music screen every 30 s and answers every button.
 */
class WatchService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var store: WatchStore
    private val probe = ProbeStats()
    private var wakeLock: PowerManager.WakeLock? = null
    private var linkJob: Job? = null
    private var tickJob: Job? = null

    @Volatile
    private var session: Session? = null

    @Volatile
    private var transport: BleTransport? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        store = WatchStore(this)
        probe.restore(store.loadProbe())
        probe.onServiceStart(System.currentTimeMillis())
        store.saveProbe(probe.snapshot())
        WatchHub.update { it.copy(probe = probe.snapshot()) }
        WatchHub.log("service created (restarts ${probe.snapshot().restarts})")
        AppManager.init(this)
        FaceManager.init(this)
        scope.launch { AppManager.restore() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            store.enabled = false
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_RESET_PROBE) {
            probe.reset(System.currentTimeMillis())
            saveProbe()
        }
        if (!hasConnectPermission()) {
            WatchHub.log("missing BLUETOOTH_CONNECT; not starting")
            stopSelf()
            return START_NOT_STICKY
        }
        startInForeground("Conectando…")
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "cmfcompanion:link")
                .apply { acquire() }
        }
        if (tickJob?.isActive != true) tickJob = scope.launch { tickLoop() }
        if (linkJob?.isActive != true) linkJob = scope.launch { linkLoop() }
        return START_STICKY
    }

    override fun onDestroy() {
        WatchHub.log("service destroyed")
        AppManager.pause()
        scope.cancel()
        transport?.close()
        session = null
        wakeLock?.takeIf { it.isHeld }?.release()
        WatchHub.update { it.copy(link = if (it.link == Link.KEY_REJECTED) it.link else Link.IDLE) }
        super.onDestroy()
    }

    private fun hasConnectPermission() = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private suspend fun linkLoop() {
        val backoff = Backoff()
        while (scope.isActive) {
            val address = store.address
            if (address == null || !store.enabled) {
                WatchHub.log("no watch to connect to; stopping")
                stopSelf()
                return
            }
            val autoConnect = backoff.failures >= DIRECT_ATTEMPTS
            setLink(Link.CONNECTING, if (autoConnect) "Esperando a que el reloj esté cerca" else "Conectando")
            val t = BleTransport(this, address, store.name ?: "CMF Watch").apply { log = { WatchHub.log("ble: $it") } }
            transport = t
            try {
                t.connect(autoConnect)
                val s = Session(t).apply {
                    log = { dir, text -> if (dir != "..") WatchHub.log("$dir $text") }
                    onPrompt = { setLink(Link.AWAITING_ACCEPT, "Acepta el emparejamiento en el reloj") }
                }
                val key = store.authkey()
                if (key != null) {
                    s.login(key)
                } else {
                    s.pair(onKey = { store.saveAuthkey(it) })
                }
                session = s
                backoff.reset()
                onConnected(s)
                t.disconnected.await()
                WatchHub.log("link lost")
            } catch (e: CancellationException) {
                throw e
            } catch (e: AuthError) {
                WatchHub.log("auth failed: ${e.message}")
                store.enabled = false
                setLink(Link.KEY_REJECTED, "El reloj rechazó la clave. Vuelve a emparejarlo.")
                t.close()
                stopSelf()
                return
            } catch (e: Exception) {
                WatchHub.log("connect failed: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                session = null
                AppManager.attach(null)
                FaceManager.attach(null)
                t.close()
            }
            val wait = backoff.next()
            setLink(Link.RETRYING, "Reintento en ${wait / 1000} s")
            delay(wait)
        }
    }

    private suspend fun onConnected(s: Session) {
        setLink(Link.CONNECTED, "Conectado")
        s.onMessage(::onWatchMessage)
        runCatching { s.firmwareVersion() }.onSuccess { fw -> WatchHub.update { it.copy(firmware = fw) } }
        refreshBattery(s)
        // A running app gets the screen back; otherwise the probe shows its counters.
        AppManager.attach(s)
        FaceManager.attach(s)
        if (!AppManager.isRunning) pushStatus(s, "conectado")
    }

    private fun onWatchMessage(msg: Message) {
        when (msg.op) {
            Ops.MUSIC_BUTTON -> {
                val button = MusicButtons.decode(msg.payload) ?: return
                val n = probe.press(button)
                saveProbe()
                WatchHub.update { it.copy(lastButton = "$button #$n") }
                WatchHub.log("button $button #$n")
                if (AppManager.press(button)) return
                val s = session ?: return
                scope.launch {
                    runCatching {
                        pushStatus(s, "$button #$n")
                        if (button == MusicButtons.PLAY) s.notify("Botón", "play #$n ${clock()}")
                    }.onFailure { WatchHub.log("button reply failed: ${it.message}") }
                }
            }
            Ops.FIND_PHONE -> WatchHub.log("watch asked to find the phone")
            // The watch volunteers its battery right after TIME, before any request.
            Ops.BATTERY -> {
                val b = Payloads.parseBattery(msg.payload)
                WatchHub.update { it.copy(battery = b.level) }
                updateNotification()
            }
            in QUIET -> Unit
            else -> WatchHub.log("unhandled ${msg.op} ${msg.payload.size}B ${msg.payload.copyOf(minOf(32, msg.payload.size)).toHex()}")
        }
    }

    private suspend fun tickLoop() {
        var ticks = 0
        while (scope.isActive) {
            delay(TICK_MS)
            val gap = probe.tick(System.currentTimeMillis())
            saveProbe()
            if (gap > PAUSE_MS) WatchHub.log("tick gap ${gap / 1000} s (frozen?)")
            val s = session ?: continue
            runCatching {
                if (!AppManager.isRunning) pushStatus(s, WatchHub.state.value.lastButton ?: "sin botones")
                if (++ticks % BATTERY_EVERY_TICKS == 0) refreshBattery(s)
            }.onFailure { WatchHub.log("tick update failed: ${it.message}") }
        }
    }

    private suspend fun refreshBattery(s: Session) {
        runCatching { s.battery() }.onSuccess { b ->
            WatchHub.update { it.copy(battery = b.level) }
            updateNotification()
        }
    }

    /** Shows the probe counters on the watch's music screen. */
    private suspend fun pushStatus(s: Session, line1: String) {
        val p = probe.snapshot()
        val line2 = "${p.minutes(System.currentTimeMillis())} min · ${p.ticks} t · ${p.pauses} p"
        s.setMusic(line1, line2, Payloads.MUSIC_PLAYING)
    }

    private fun saveProbe() {
        val snap = probe.snapshot()
        store.saveProbe(snap)
        WatchHub.update { it.copy(probe = snap) }
    }

    private fun setLink(link: Link, detail: String) {
        WatchHub.update { it.copy(link = link, detail = detail, address = store.address, name = store.name) }
        updateNotification()
    }

    private fun clock() = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

    private fun notificationText(): String {
        val st = WatchHub.state.value
        val battery = st.battery?.let { " · $it%" } ?: ""
        return st.detail.ifEmpty { "Conectando…" } + battery
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Conexión con el reloj", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_watch)
            .setContentTitle(store.name ?: "CMF Companion")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun startInForeground(text: String) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(text), type)
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(notificationText()))
    }

    companion object {
        const val ACTION_STOP = "dev.cmfcompanion.STOP"
        const val ACTION_RESET_PROBE = "dev.cmfcompanion.RESET_PROBE"
        private const val CHANNEL = "watch_link"
        private const val NOTIFICATION_ID = 4201
        private const val TICK_MS = 30_000L
        private const val PAUSE_MS = 75_000L
        private const val BATTERY_EVERY_TICKS = 20
        private const val DIRECT_ATTEMPTS = 3

        /** Acknowledgements of what we sent; nothing to do with them. */
        private val QUIET = setOf(Ops.MUSIC_INFO_ACK, Ops.APP_NOTIFICATION_ACK, Ops.CONTACTS_ACK, Ops.FIND_WATCH_ACK)

        fun start(context: Context, action: String? = null) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, WatchService::class.java).setAction(action),
            )
        }

        fun stop(context: Context) {
            context.startService(Intent(context, WatchService::class.java).setAction(ACTION_STOP))
        }
    }
}
