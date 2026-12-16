package dev.cmfcompanion.faces

import android.content.Context
import android.graphics.Bitmap
import dev.cmfcompanion.core.Session
import dev.cmfcompanion.runtime.face.ClockPlacement
import dev.cmfcompanion.runtime.face.DataHub
import dev.cmfcompanion.watch.WatchHub
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

data class FacesState(
    val activeId: String? = null,
    val activeName: String? = null,
    /** What is happening now ("Dibujando…", "Subiendo…"), or null when idle. */
    val busy: String? = null,
    val progress: Float? = null,
    val uploadedAt: Long = 0,
    /** A new image is drawn but the watch is away; it goes up when the watch is back. */
    val pending: Boolean = false,
    val lastError: String? = null,
)

/**
 * Keeps the chosen face on the watch up to date (DESIGN.md §3.5). The face is drawn on the phone
 * and sent as a photo dial; the watch draws its own clock on top. Drawn again when apps publish
 * new data (`watch.publish`), every [FaceRepository.refreshMinutes] for live faces, and when the
 * watch comes back; uploaded only when the picture changed.
 */
@OptIn(FlowPreview::class)
object FaceManager {
    private val _state = MutableStateFlow(FacesState())
    val state: StateFlow<FacesState> = _state.asStateFlow()

    /** `env.data`: what apps publish with `watch.publish`. */
    val data = DataHub()

    lateinit var repo: FaceRepository
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private val wake = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var session: Session? = null

    @Synchronized
    fun init(context: Context) {
        if (::repo.isInitialized) return
        repo = FaceRepository(context)
        repo.savedData?.let { s -> runCatching { data.restore(Json.parseToJsonElement(s) as JsonObject) } }
        scope.launch { refreshState() }
        // New data: save it and redraw (debounced: apps publish in bursts).
        scope.launch {
            data.version.drop(1).debounce(DATA_DEBOUNCE_MS).collect {
                repo.savedData = data.snapshot().toString()
                wake.trySend(Unit)
            }
        }
        scope.launch {
            while (true) {
                delay(repo.refreshMinutes * 60_000L)
                wake.trySend(Unit)
            }
        }
        scope.launch { for (u in wake) runCatching { update(force = false) } }
    }

    /** The watch session to upload to, or null while the watch is away. */
    fun attach(s: Session?) {
        session = s
        if (s != null) wake.trySend(Unit)
    }

    /** Puts [id] on the watch now and keeps it up to date. Throws when it cannot draw or upload. */
    suspend fun activate(id: String) = withContext(Dispatchers.Default) {
        repo.activeId = id
        repo.uploadedHash = null
        refreshState()
        update(force = true)
    }

    /** Stops updating the face (what is on the watch stays). */
    fun deactivate() {
        repo.activeId = null
        repo.uploadedHash = null
        _state.value = FacesState()
    }

    /**
     * What the watch would show for [id] with [settings] (RGB565, round mask), without uploading,
     * with an approximation of the watch's own clock at [clock] on top.
     */
    // Off the main thread: QuickJS and drawing take up to a second (the UI froze with "ANR Warning").
    suspend fun preview(id: String, settings: Map<String, JsonElement>? = null, clock: ClockPlacement? = null): Bitmap =
        withContext(Dispatchers.Default) { previewNow(id, settings, clock) }

    private suspend fun previewNow(id: String, settings: Map<String, JsonElement>?, clock: ClockPlacement?): Bitmap {
        val (entry, src) = repo.find(id) ?: error("no face with id $id")
        val now = System.currentTimeMillis()
        val r = FaceRenderer.render(src, settings ?: repo.settings(id), now, data.snapshot())
        val shown = r.preview().also { r.bitmap.recycle() }
        return ClockOverlay.draw(shown, clock ?: repo.clock(entry.manifest), now).also { shown.recycle() }
    }

    private suspend fun refreshState() {
        val id = repo.activeId
        val name = id?.let { repo.find(it)?.first?.manifest?.name }
        _state.update { it.copy(activeId = id, activeName = name, uploadedAt = repo.uploadedAt) }
    }

    private suspend fun update(force: Boolean) = mutex.withLock {
        val id = repo.activeId ?: return@withLock
        val (entry, src) = repo.find(id) ?: run {
            WatchHub.log("face $id is gone; no longer updating it")
            deactivate()
            return@withLock
        }
        val m = entry.manifest
        // A face that does not change only needs to go up once.
        if (!force && !m.isLive && repo.uploadedHash != null) return@withLock
        _state.update { it.copy(busy = "Dibujando…", lastError = null) }
        try {
            val r = FaceRenderer.render(src, repo.settings(id), System.currentTimeMillis(), data.snapshot())
            val blob = r.dialBlob()
            r.bitmap.recycle()
            val clock = repo.clock(m)
            val hash = FaceRepository.hash(blob + "${clock.style},${clock.x},${clock.y},${clock.color}".toByteArray())
            if (!force && hash == repo.uploadedHash) {
                _state.update { it.copy(busy = null, pending = false) }
                return@withLock
            }
            val s = session
            if (s == null) {
                _state.update { it.copy(busy = null, pending = true) }
                return@withLock
            }
            _state.update { it.copy(busy = "Subiendo…", progress = 0f) }
            // Open question (AGENTS.md): does a new photo dial replace the old one or add another?
            runCatching { s.listDials() }.onSuccess { WatchHub.log("dials before: $it") }
            val t0 = System.currentTimeMillis()
            val ok = s.uploadPhotoDial(blob, clock.style, clock.x, clock.y, clock.color565) { done, total ->
                _state.update { it.copy(progress = done.toFloat() / total) }
            }
            if (!ok) error("el reloj rechazó la carátula")
            repo.uploadedHash = hash
            repo.uploadedAt = System.currentTimeMillis()
            WatchHub.log("face ${m.id} uploaded (${blob.size / 1024} KB, ${(repo.uploadedAt - t0) / 1000} s)")
            runCatching { s.listDials() }.onSuccess { WatchHub.log("dials after: $it") }
            _state.update { it.copy(busy = null, progress = null, pending = false, uploadedAt = repo.uploadedAt) }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            WatchHub.log("face ${m.id}: ${e.message}")
            _state.update { it.copy(busy = null, progress = null, lastError = e.message) }
            if (force) throw e
        }
    }

    private const val DATA_DEBOUNCE_MS = 5_000L
}
