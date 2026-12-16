package dev.cmfcompanion.runtime

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.define
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs one cmfkit JS app in its own QuickJS runtime, with the semantics of the web worker
 * (web/src/lib/apps/sandbox.worker.ts): `start`, `onButton`, `tick` and `stop` share one queue
 * and never overlap; a tick is skipped while the previous one is pending; buttons queue up;
 * handler errors are logged and the app keeps running; `stop` gets [STOP_GRACE_MS].
 *
 * The QuickJS runtime lives on its own thread for the app's whole life.
 */
class AppHost(
    private val source: String,
    private val screen: AppScreen,
    private val storage: AppStorage,
    private val http: AppHttp? = UrlConnectionHttp(),
    private val savedSettings: Map<String, JsonElement> = emptyMap(),
    /** level is debug/info/warn/error. */
    private val log: (level: String, text: String) -> Unit = { _, _ -> },
    /** Called once the app has stopped, whether by [stop] or by `watch.exit()`. */
    private val onStopped: () -> Unit = {},
    private val callTimeoutMs: Long = CALL_TIMEOUT_MS,
    /** `watch.publish(key, value)`: (app id, key, JSON or "" to remove). */
    private val publish: (appId: String, key: String, json: String) -> Unit = { _, _, _ -> },
    /** `watch.location()`; null when the phone gives no location. */
    private val location: AppLocation? = null,
) {
    lateinit var manifest: AppManifest
        private set

    val handlerErrors: Int get() = errors.get()
    val isRunning: Boolean get() = running.get()

    private sealed interface Call {
        data object Start : Call
        data object Tick : Call
        data class Button(val name: String) : Call
        data object Stop : Call
    }

    private val running = AtomicBoolean(false)
    private val ticking = AtomicBoolean(false)
    private val errors = AtomicInteger(0)
    private val queue = Channel<Call>(Channel.UNLIMITED)
    private val stopped = CompletableDeferred<Unit>()
    private lateinit var thread: ExecutorCoroutineDispatcher
    private lateinit var scope: CoroutineScope
    private lateinit var js: QuickJs
    private var worker: Job? = null
    private var ticker: Job? = null

    /**
     * Loads the module, checks the manifest and queues `start`. Throws [AppLoadException] (bad
     * source) or [ManifestException]; nothing is left running when it throws.
     */
    suspend fun start() {
        check(!::js.isInitialized) { "an AppHost runs once" }
        if (source.toByteArray().size > AppManifest.MAX_SOURCE_BYTES) {
            throw AppLoadException("source is larger than ${AppManifest.MAX_SOURCE_BYTES / 1024} KB")
        }
        thread = Executors.newSingleThreadExecutor { r -> Thread(r, "cmf-app").apply { isDaemon = true } }
            .asCoroutineDispatcher()
        scope = CoroutineScope(SupervisorJob() + thread)
        try {
            withContext(thread) {
                js = QuickJs.create(thread)
                js.memoryLimit = MEMORY_LIMIT
                bindHost()
                manifest = load(js, source)
                val settings = manifest.resolveSettings(savedSettings)
                val saved = JsonObject(
                    storage.loadAll(manifest.id).mapNotNull { (k, v) ->
                        runCatching { k to Json.parseToJsonElement(v) }.getOrNull()
                    }.toMap(),
                )
                js.evaluate<Any?>("__cmf.configure($settings, $saved)", "configure.js")
            }
        } catch (e: Throwable) {
            shutdown()
            throw e
        }
        running.set(true)
        worker = scope.launch { work() }
        queue.trySend(Call.Start)
    }

    /** Queues a button press (play, next, prev, raw:xxxx…). Ignored once the app stopped. */
    fun press(button: String) {
        if (running.get()) queue.trySend(Call.Button(button))
    }

    /** Stops the app: queued work runs, then `stop`, up to [graceMs]; then the runtime closes. */
    suspend fun stop(graceMs: Long = STOP_GRACE_MS) {
        if (!::js.isInitialized) return
        if (running.getAndSet(false)) {
            ticker?.cancel()
            queue.trySend(Call.Stop)
        }
        if (withTimeoutOrNull(graceMs) { stopped.await() } == null) {
            log("warn", "${manifest.id}: stop took longer than ${graceMs} ms; closing")
            withContext(NonCancellable) { worker?.cancelAndJoin() }
            finish()
        }
    }

    private suspend fun work() {
        for (call in queue) {
            when (call) {
                Call.Start -> {
                    invoke("start")
                    startTicker()
                }
                Call.Tick -> try { invoke("tick") } finally { ticking.set(false) }
                is Call.Button -> invoke("onButton", JsonPrimitive(call.name))
                Call.Stop -> {
                    invoke("stop")
                    finish()
                    return
                }
            }
        }
    }

    private fun startTicker() {
        val seconds = manifest.tickSeconds ?: return
        if (!running.get()) return
        val periodMs = (seconds * 1000).toLong()
        ticker = scope.launch {
            while (isActive && running.get()) {
                delay(periodMs)
                if (running.get() && ticking.compareAndSet(false, true)) queue.trySend(Call.Tick)
            }
        }
    }

    private suspend fun invoke(name: String, vararg args: JsonElement) {
        try {
            // Cancelling the coroutine interrupts the JS, runaway loops included.
            withTimeout(callTimeoutMs) {
                js.evaluate<Any?>("await __cmf.call(${JsonPrimitive(name)}, ${JsonArray(args.toList())})", "$name.js", asModule = true)
            }
        } catch (e: TimeoutCancellationException) {
            errors.incrementAndGet()
            log("error", "${manifest.id}.$name: still running after $callTimeoutMs ms; interrupted")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Interrupted (timeout) or an engine error outside the handler's own try/catch.
            errors.incrementAndGet()
            log("error", "${manifest.id}.$name: ${e.message ?: e::class.simpleName}")
        }
    }

    private fun finish() {
        if (stopped.isCompleted) return
        running.set(false)
        shutdown()
        stopped.complete(Unit)
        onStopped()
    }

    private fun shutdown() {
        if (::scope.isInitialized) scope.coroutineContext[Job]?.cancel()
        if (::js.isInitialized) runCatching { js.close() }
        if (::thread.isInitialized) thread.close()
    }

    private suspend fun bindHost() {
        val appName = { if (::manifest.isInitialized) manifest.id else "app" }
        js.define("__host") {
            function("log") { a -> log(a.str(0), "${appName()}: ${a.str(1)}"); null }
            function("handlerError") { a ->
                errors.incrementAndGet()
                log("error", "${appName()}.${a.str(0)}: ${a.str(1)}")
                null
            }
            function("zoneOk") { a -> DateFormat.zoneOk(a.str(0)) }
            function("zone") { _ -> DateFormat.zone() }
            function("fmtDate") { a ->
                DateFormat.format((a.getOrNull(0) as? Number)?.toDouble() ?: Double.NaN, a.str(1), a.str(2), a.str(3))
            }
            function("storageSet") { a -> storage.put(manifest.id, a.str(0), a.str(1)); null }
            function("publish") { a -> publish(manifest.id, a.str(0), a.str(1)); null }
            function("exit") { _ ->
                log("info", "${appName()}: exit()")
                scope.launch { stop() }
                null
            }
            asyncFunction("sleep") { a -> delay((a.getOrNull(0) as? Number)?.toLong() ?: 0L); null }
            asyncFunction("screen") { a -> drawScreen(a.str(0), Json.parseToJsonElement(a.str(1)) as JsonArray); null }
            asyncFunction("fetch") { a -> doFetch(a.str(0), a.str(1)) }
            asyncFunction("location") { a -> doLocation((a.getOrNull(0) as? Number)?.toLong() ?: 1_800_000L) }
        }
        js.evaluate<Any?>(PRELUDE, "prelude.js")
    }

    private suspend fun drawScreen(kind: String, a: JsonArray) {
        fun s(i: Int) = (a.getOrNull(i) as? JsonPrimitive)?.contentOrNull ?: ""
        when (kind) {
            "status" -> screen.status(s(0), s(1), (a.getOrNull(2) as? JsonPrimitive)?.contentOrNull != "false")
            "card" -> screen.card(s(0), s(1))
            "ticker" -> screen.ticker(s(0), s(1).toDoubleOrNull()?.toInt() ?: 0)
            "menu" -> screen.menu(a.map { r ->
                val row = r as JsonArray
                ((row[0] as JsonPrimitive).content) to ((row[1] as JsonPrimitive).content)
            })
            "buzz" -> screen.buzz()
            else -> error("unknown screen call $kind")
        }
    }

    private suspend fun doLocation(maxAgeMs: Long): String {
        if ("location" !in manifest.permissions) {
            return buildJsonObject { put("error", "the app did not declare permissions: ['location']") }.toString()
        }
        val fix = try {
            location?.current(maxAgeMs.coerceAtLeast(0))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            log("warn", "${manifest.id}: location failed: ${e.message}")
            null
        }
        return buildJsonObject {
            if (fix == null) put("fix", JsonNull)
            else put("fix", buildJsonObject {
                put("lat", fix.lat)
                put("lon", fix.lon)
                fix.accuracyM?.let { put("accuracy", it) }
                put("time", fix.timeMs)
            })
        }.toString()
    }

    private suspend fun doFetch(url: String, initJson: String): String {
        fun fail(msg: String) = buildJsonObject { put("error", msg) }.toString()
        if ("network" !in manifest.permissions) return fail("the app did not declare permissions: ['network']")
        val client = http ?: return fail("network is disabled")
        return try {
            val init = Json.parseToJsonElement(initJson).jsonObject
            val headers = (init["headers"] as? JsonObject)?.mapValues { (_, v) ->
                (v as? JsonPrimitive)?.contentOrNull ?: ""
            } ?: emptyMap()
            val body = (init["body"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
            val method = (init["method"] as? JsonPrimitive)?.contentOrNull ?: "GET"
            val r = client.fetch(HttpRequest(url, method, headers, body))
            buildJsonObject {
                put("url", r.url)
                put("status", r.status)
                put("statusText", r.statusText)
                put("headers", JsonObject(r.headers.mapValues { JsonPrimitive(it.value) }))
                put("body", r.body)
            }.toString()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            fail(e.message ?: e::class.simpleName ?: "error")
        }
    }

    companion object {
        const val STOP_GRACE_MS = 1500L
        /** Longest a handler call may take (runaway loops); awaiting network or timers counts. */
        const val CALL_TIMEOUT_MS = 120_000L
        const val MEMORY_LIMIT = 64L * 1024 * 1024

        internal fun resource(name: String): String =
            AppHost::class.java.getResourceAsStream("/cmf/$name")!!.use { String(it.readBytes(), Charsets.UTF_8) }

        /** locale.js (Intl, toLocale*) and then prelude.js (watch, timers, fetch…). */
        val PRELUDE: String by lazy { resource("locale.js") + "\n" + resource("prelude.js") }

        private fun Array<Any?>.str(i: Int): String = getOrNull(i)?.toString() ?: ""

        /** Evaluates the module and returns its manifest; the module's top level runs. */
        private suspend fun load(js: QuickJs, source: String): AppManifest {
            try {
                js.addModule("app", source)
                js.evaluate<Any?>("import * as m from 'app'; __cmf.attach(m)", "boot.js", asModule = true)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                throw AppLoadException("the app failed to load: ${e.message ?: e::class.simpleName}", e)
            }
            val json = js.evaluate<String>("globalThis.__manifestJson")
            return AppManifest.parse(json)
        }

        /**
         * Reads an app's manifest without running it as an app (its module top level still
         * runs), in a throwaway runtime: for install and the app list.
         */
        suspend fun inspect(source: String, timeoutMs: Long = 4000): AppManifest {
            if (source.toByteArray().size > AppManifest.MAX_SOURCE_BYTES) {
                throw AppLoadException("source is larger than ${AppManifest.MAX_SOURCE_BYTES / 1024} KB")
            }
            val t = Executors.newSingleThreadExecutor { r -> Thread(r, "cmf-inspect").apply { isDaemon = true } }
                .asCoroutineDispatcher()
            try {
                return withContext(t) {
                    val js = QuickJs.create(t)
                    try {
                        js.memoryLimit = MEMORY_LIMIT
                        js.define("__host") {
                            for (name in listOf("log", "handlerError", "storageSet", "publish", "exit")) function(name) { _ -> null }
                            function("zoneOk") { a -> DateFormat.zoneOk(a.str(0)) }
                            function("zone") { _ -> DateFormat.zone() }
                            function("fmtDate") { a ->
                                DateFormat.format((a.getOrNull(0) as? Number)?.toDouble() ?: Double.NaN, a.str(1), a.str(2), a.str(3))
                            }
                            asyncFunction("sleep") { _ -> null }
                            asyncFunction("screen") { _ -> null }
                            asyncFunction("fetch") { _ -> """{"error":"no network while inspecting"}""" }
                            asyncFunction("location") { _ -> """{"fix":null}""" }
                        }
                        js.evaluate<Any?>(PRELUDE, "prelude.js")
                        try {
                            withTimeout(timeoutMs) { load(js, source) }
                        } catch (e: TimeoutCancellationException) {
                            throw AppLoadException("the app took more than $timeoutMs ms to load")
                        }
                    } finally {
                        js.close()
                    }
                }
            } finally {
                t.close()
            }
        }
    }
}

class AppLoadException(message: String, cause: Throwable? = null) : Exception(message, cause)
