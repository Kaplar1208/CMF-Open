package dev.cmfcompanion.runtime.face

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.define
import com.dokar.quickjs.binding.function
import dev.cmfcompanion.runtime.AppHost
import dev.cmfcompanion.runtime.AppLoadException
import dev.cmfcompanion.runtime.DateFormat
import dev.cmfcompanion.runtime.ManifestException
import dev.cmfcompanion.runtime.SettingSpec
import dev.cmfcompanion.runtime.parseSettings
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import java.util.concurrent.Executors

/** Where and how the watch draws its own clock on top of a photo face. */
data class ClockPlacement(val style: Int, val x: Int, val y: Int, val color: String) {
    /** The clock colour as RGB565, for `uploadPhotoDial`. */
    val color565: Int get() {
        val v = color.removePrefix("#").toInt(16)
        val r = (v shr 16) and 0xff; val g = (v shr 8) and 0xff; val b = v and 0xff
        return ((r shr 3) shl 11) or ((g shr 2) shl 5) or (b shr 3)
    }
}

/** `export const face = {...}` of a cmfkit face (web/src/lib/faces/types.ts). */
data class FaceManifest(
    val id: String,
    val name: String,
    val version: String,
    val description: String,
    val author: String?,
    val tags: List<String>,
    val clock: ClockPlacement,
    val settings: List<SettingSpec>,
    /** Set when the face shows today's data; such faces are worth re-rendering. */
    val live: String?,
    val raw: String,
) {
    val isLive: Boolean get() = live != null || "live" in tags

    fun resolveSettings(saved: Map<String, JsonElement>): JsonObject = JsonObject(
        settings.associate { s ->
            s.key to (saved[s.key]?.takeIf { it !is JsonNull } ?: dev.cmfcompanion.runtime.AppManifest.defaultOf(s))
        },
    )

    companion object {
        private val ID = Regex("^[a-z0-9][a-z0-9-]{1,39}$")
        private val HEX = Regex("^#[0-9a-fA-F]{6}$")

        fun parse(json: String): FaceManifest {
            val root = runCatching { Json.parseToJsonElement(json) }.getOrNull() as? JsonObject
                ?: throw ManifestException(listOf("the module must `export const face = {...}`"))
            val errors = mutableListOf<String>()
            fun str(o: JsonObject?, k: String) = (o?.get(k) as? JsonPrimitive)?.takeIf { it.isString }?.content
            val id = str(root, "id")
            if (id == null || !ID.matches(id)) errors += "face.id: 2-40 chars of a-z, 0-9 and \"-\""
            val name = str(root, "name")?.takeIf { it.isNotBlank() } ?: run { errors += "face.name is required"; null }
            val version = str(root, "version")
            if (version == null || !Regex("^\\d+\\.\\d+\\.\\d+").containsMatchIn(version)) errors += "face.version must be semver"
            val description = str(root, "description") ?: run { errors += "face.description is required"; null }
            val c = root["clock"] as? JsonObject
            var clock: ClockPlacement? = null
            if (c == null) {
                errors += "face.clock: { style, x, y, color } is required"
            } else {
                val style = (c["style"] as? JsonPrimitive)?.intOrNull
                val x = (c["x"] as? JsonPrimitive)?.doubleOrNull
                val y = (c["y"] as? JsonPrimitive)?.doubleOrNull
                val color = str(c, "color")
                if (style == null || style !in 0..4) errors += "face.clock.style must be 0-4"
                if (x == null || y == null || x !in 0.0..466.0 || y !in 0.0..466.0) errors += "face.clock.x and y must be within 0-466"
                if (color == null || !HEX.matches(color)) errors += "face.clock.color must be \"#rrggbb\""
                if (errors.isEmpty()) clock = ClockPlacement(style!!, x!!.toInt(), y!!.toInt(), color!!)
            }
            val settings = parseSettings(root["settings"] as? JsonArray, "face", errors)
            val tags = (root["tags"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()
            if (errors.isNotEmpty()) throw ManifestException(errors)
            return FaceManifest(
                id!!, name!!, version!!, description!!, str(root, "author"), tags, clock!!, settings,
                str(root, "live"), json,
            )
        }
    }
}

/**
 * Renders cmfkit faces: `draw(ctx, env)` runs in a fresh QuickJS runtime on its own thread and
 * its Canvas 2D calls land on a [Raster]. One render at a time per call; nothing is kept.
 */
object FaceHost {
    const val SIZE = 466
    const val RENDER_TIMEOUT_MS = 20_000L
    const val MEMORY_LIMIT = 128L * 1024 * 1024

    val PRELUDE: String by lazy { AppHost.resource("locale.js") + "\n" + AppHost.resource("face-prelude.js") }

    /** Reads the manifest (the module's top level runs, `draw` does not). */
    suspend fun inspect(source: String): FaceManifest = withRuntime(null) { js, _ -> load(js, source) }

    /**
     * Draws the face on [raster] (which must be [SIZE]×[SIZE]) and returns its manifest.
     * [data] becomes `env.data`; [nowMs] is `env.now`.
     */
    suspend fun render(
        source: String,
        raster: Raster,
        savedSettings: Map<String, JsonElement> = emptyMap(),
        nowMs: Long = System.currentTimeMillis(),
        data: JsonObject = JsonObject(emptyMap()),
        timeoutMs: Long = RENDER_TIMEOUT_MS,
    ): FaceManifest = withRuntime(Canvas2D(raster)) { js, canvas ->
        val m = load(js, source)
        val settings = m.resolveSettings(savedSettings)
        try {
            withTimeout(timeoutMs) {
                js.evaluate<Any?>(
                    "await __face.render($SIZE, $settings, $nowMs, $data)",
                    "render.js",
                    asModule = true,
                )
            }
        } catch (e: TimeoutCancellationException) {
            throw FaceRenderException("${m.id}: draw() took longer than $timeoutMs ms")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw FaceRenderException("${m.id}: ${e.message ?: e::class.simpleName}", e)
        }
        check(canvas != null)
        m
    }

    private suspend fun <T> withRuntime(canvas: Canvas2D?, block: suspend (QuickJs, Canvas2D?) -> T): T {
        val t = Executors.newSingleThreadExecutor { r -> Thread(r, "cmf-face").apply { isDaemon = true } }
            .asCoroutineDispatcher()
        try {
            return withContext(t) {
                val js = QuickJs.create(t)
                try {
                    js.memoryLimit = MEMORY_LIMIT
                    bind(js, canvas)
                    js.evaluate<Any?>(PRELUDE, "face-prelude.js")
                    block(js, canvas)
                } finally {
                    js.close()
                }
            }
        } finally {
            t.close()
        }
    }

    private fun bind(js: QuickJs, canvas: Canvas2D?) {
        js.define("__host") {
            function("zoneOk") { a -> DateFormat.zoneOk(a[0]?.toString() ?: "") }
            function("zone") { _ -> DateFormat.zone() }
            function("fmtDate") { a ->
                DateFormat.format((a.getOrNull(0) as? Number)?.toDouble() ?: Double.NaN, a[1]?.toString() ?: "", a[2]?.toString() ?: "", a[3]?.toString() ?: "")
            }
        }
        js.define("__k") {
            function("run") { a -> canvas?.run(a[0] as String); null }
            function("measure") { a ->
                val font = Css.font(a[0] as String) ?: Css.DEFAULT_FONT
                canvas?.measureJson(font, a[1]?.toString() ?: "") ?: """{"width":0,"ascent":0,"descent":0}"""
            }
            function("read") { a ->
                val n = IntArray(4) { (a[it] as Number).toInt() }
                canvas?.raster?.read(n[0], n[1], n[2], n[3]) ?: ByteArray(maxOf(0, n[2] * n[3] * 4))
            }
            function("write") { a ->
                val r = canvas?.raster ?: return@function null
                val bytes = a[0] as ByteArray
                val (imgW, imgH, dx, dy) = IntArray(4) { (a[1 + it] as Number).toInt() }.toList()
                var sx = (a[5] as Number).toInt(); var sy = (a[6] as Number).toInt()
                var sw = (a[7] as Number).toInt(); var sh = (a[8] as Number).toInt()
                if (sw < 0) { sx += sw; sw = -sw }
                if (sh < 0) { sy += sh; sh = -sh }
                val x0 = maxOf(sx, 0); val y0 = maxOf(sy, 0)
                val x1 = minOf(sx + sw, imgW); val y1 = minOf(sy + sh, imgH)
                if (x1 <= x0 || y1 <= y0) return@function null
                val w = x1 - x0; val h = y1 - y0
                val out = ByteArray(w * h * 4)
                for (row in 0 until h) {
                    System.arraycopy(bytes, ((y0 + row) * imgW + x0) * 4, out, row * w * 4, w * 4)
                }
                r.write(out, dx + x0, dy + y0, w, h)
                null
            }
        }
    }

    private suspend fun load(js: QuickJs, source: String): FaceManifest {
        try {
            js.addModule("face", source)
            js.evaluate<Any?>("import * as m from 'face'; __face.attach(m)", "boot.js", asModule = true)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw AppLoadException("the face failed to load: ${e.message ?: e::class.simpleName}", e)
        }
        val m = FaceManifest.parse(js.evaluate<String>("globalThis.__faceJson"))
        if (js.evaluate<Boolean>("globalThis.__hasDraw") != true) {
            throw ManifestException(listOf("the module must `export default function draw(ctx, env)`"))
        }
        return m
    }
}

class FaceRenderException(message: String, cause: Throwable? = null) : Exception(message, cause)
