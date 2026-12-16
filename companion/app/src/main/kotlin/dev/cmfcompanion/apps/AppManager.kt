package dev.cmfcompanion.apps

import android.content.Context
import dev.cmfcompanion.core.Session
import dev.cmfcompanion.faces.FaceManager
import dev.cmfcompanion.runtime.AppHost
import dev.cmfcompanion.runtime.SessionScreen
import dev.cmfcompanion.runtime.UrlConnectionHttp
import dev.cmfcompanion.watch.WatchHub
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class AppsState(
    val runningId: String? = null,
    val runningName: String? = null,
    val errors: Int = 0,
    val lastError: String? = null,
)

/**
 * The one JS app on the watch's music screen (DESIGN.md §3.4: one active app at a time). Lives in
 * the app process, beside [dev.cmfcompanion.watch.WatchService]; the app keeps running while the
 * watch is away and its last screen is sent again when the watch comes back.
 */
object AppManager {
    private val _state = MutableStateFlow(AppsState())
    val state: StateFlow<AppsState> = _state.asStateFlow()

    lateinit var repo: AppRepository
        private set
    private lateinit var location: AndroidLocation

    private val screen = SessionScreen()
    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var host: AppHost? = null

    val isRunning: Boolean get() = host?.isRunning == true

    @Synchronized
    fun init(context: Context) {
        if (!::repo.isInitialized) {
            repo = AppRepository(context)
            location = AndroidLocation(context)
        }
    }

    /** The watch session to draw on, or null while the watch is away. */
    suspend fun attach(session: Session?) = screen.attach(session)

    /** Routes a watch button to the running app. False when no app is running. */
    fun press(button: String): Boolean {
        val h = host?.takeIf { it.isRunning } ?: return false
        h.press(button)
        return true
    }

    /** Starts the app with [id], stopping the current one first. Throws if it cannot load. */
    suspend fun start(id: String) = mutex.withLock {
        stopLocked()
        val (entry, source) = repo.find(id) ?: error("no app with id $id")
        screen.clear()
        _state.value = AppsState()
        lateinit var h: AppHost
        h = AppHost(
            source = source,
            screen = screen,
            storage = repo,
            http = UrlConnectionHttp(),
            savedSettings = repo.settings(id),
            log = { level, text -> onLog(level, text) },
            onStopped = { scope.launch { onStopped(h) } },
            publish = { app, key, json -> FaceManager.data.put(app, key, json) },
            location = location,
        )
        h.start()
        host = h
        repo.activeId = id
        _state.value = AppsState(runningId = id, runningName = entry.manifest.name)
        WatchHub.log("app ${entry.manifest.id} ${entry.manifest.version} started")
    }

    /** Stops the running app; it will not start again by itself. */
    suspend fun stop() = mutex.withLock {
        repo.activeId = null
        stopLocked()
    }

    /** Stops the running app but keeps it as the one to [restore] later (service shutdown). */
    fun pause() {
        scope.launch { mutex.withLock { stopLocked() } }
    }

    /** Starts the app that was running before the process died, if any. */
    suspend fun restore() {
        if (host != null) return
        val id = repo.activeId ?: return
        runCatching { start(id) }.onFailure {
            WatchHub.log("app $id could not start again: ${it.message}")
            repo.activeId = null
        }
    }

    private suspend fun stopLocked() {
        val h = host ?: return
        host = null
        h.stop()
        _state.value = AppsState()
    }

    private suspend fun onStopped(h: AppHost) {
        // watch.exit(): the app stopped itself.
        mutex.withLock {
            if (host === h) {
                host = null
                repo.activeId = null
                _state.value = AppsState()
            }
        }
    }

    private fun onLog(level: String, text: String) {
        WatchHub.log("app $level: $text")
        if (level == "error") _state.update { it.copy(errors = it.errors + 1, lastError = text.lineSequence().first()) }
    }
}
