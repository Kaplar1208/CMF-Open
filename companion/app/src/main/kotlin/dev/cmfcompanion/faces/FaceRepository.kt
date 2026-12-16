package dev.cmfcompanion.faces

import android.content.Context
import dev.cmfcompanion.runtime.face.ClockPlacement
import dev.cmfcompanion.runtime.face.FaceHost
import dev.cmfcompanion.runtime.face.FaceManifest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.io.File
import java.security.MessageDigest

/** A face the phone can draw: bundled in the APK (`assets/faces`) or installed by the user. */
data class FaceEntry(val manifest: FaceManifest, val bundled: Boolean, val file: String)

/**
 * Where faces and their settings live; the same layout as [dev.cmfcompanion.apps.AppRepository].
 * - Bundled: `assets/faces/<name>.js` (web/public/faces plus companion/faces/js, copied at build).
 * - Installed: `filesDir/faces/<id>.js`, hiding a bundled face with the same id.
 * - Settings: prefs `face_settings`; the clock placement chosen by the user: prefs `face_clock`.
 */
class FaceRepository(context: Context) {
    private val ctx = context.applicationContext
    private val dir = File(ctx.filesDir, "faces").apply { mkdirs() }
    private val settingsPrefs = ctx.getSharedPreferences("face_settings", Context.MODE_PRIVATE)
    private val clockPrefs = ctx.getSharedPreferences("face_clock", Context.MODE_PRIVATE)
    private val index = ctx.getSharedPreferences("face_index", Context.MODE_PRIVATE)
    private val state = ctx.getSharedPreferences("faces", Context.MODE_PRIVATE)

    /** The face kept up to date on the watch, or null. */
    var activeId: String?
        get() = state.getString("active", null)
        set(v) = state.edit().putString("active", v).apply()

    /** Hash of the last image the watch accepted, to skip uploading the same picture again. */
    var uploadedHash: String?
        get() = state.getString("uploaded", null)
        set(v) = state.edit().putString("uploaded", v).apply()

    var uploadedAt: Long
        get() = state.getLong("uploadedAt", 0)
        set(v) = state.edit().putLong("uploadedAt", v).apply()

    /** How often a live face is drawn again, in minutes. */
    var refreshMinutes: Int
        get() = state.getInt("refreshMin", 30)
        set(v) = state.edit().putInt("refreshMin", v.coerceIn(5, 24 * 60)).apply()

    /** `env.data` saved across restarts (DataHub snapshot). */
    var savedData: String?
        get() = state.getString("data", null)
        set(v) = state.edit().putString("data", v).apply()

    suspend fun list(): List<FaceEntry> = withContext(Dispatchers.IO) {
        val bundled = ctx.assets.list(ASSET_DIR).orEmpty().filter { it.endsWith(".js") }.mapNotNull { name ->
            entry(readAsset(name), bundled = true, file = name)
        }
        val installed = dir.listFiles { f -> f.extension == "js" }.orEmpty().mapNotNull { f ->
            entry(f.readText(), bundled = false, file = f.name)
        }
        val ids = installed.map { it.manifest.id }.toSet()
        // Live faces first: those are the ones the phone keeps up to date.
        (installed + bundled.filter { it.manifest.id !in ids })
            .sortedWith(compareBy({ !it.manifest.isLive }, { it.manifest.name.lowercase() }))
    }

    suspend fun find(id: String): Pair<FaceEntry, String>? = withContext(Dispatchers.IO) {
        val f = File(dir, "$id.js")
        if (f.isFile) {
            val src = f.readText()
            entry(src, bundled = false, file = f.name)?.let { return@withContext it to src }
        }
        for (name in ctx.assets.list(ASSET_DIR).orEmpty()) {
            if (!name.endsWith(".js")) continue
            val src = readAsset(name)
            val e = entry(src, bundled = true, file = name) ?: continue
            if (e.manifest.id == id) return@withContext e to src
        }
        null
    }

    /** Checks the face (it must load and have a valid `face` manifest) and saves it. */
    suspend fun install(source: String): FaceManifest {
        val m = FaceHost.inspect(source)
        withContext(Dispatchers.IO) {
            File(dir, "${m.id}.js").writeText(source)
            index.edit().putString(hash(source), m.raw).apply()
        }
        return m
    }

    suspend fun uninstall(id: String) = withContext(Dispatchers.IO) {
        File(dir, "$id.js").delete()
        Unit
    }

    fun settings(id: String): Map<String, JsonElement> =
        settingsPrefs.getString(id, null)?.let { runCatching { Json.parseToJsonElement(it) as JsonObject }.getOrNull() }
            ?: emptyMap()

    fun saveSettings(id: String, values: Map<String, JsonElement>) {
        settingsPrefs.edit().putString(id, JsonObject(values).toString()).apply()
    }

    /** The user's clock placement for [m], or the face's own. */
    fun clock(m: FaceManifest): ClockPlacement {
        val o = clockPrefs.getString(m.id, null)?.let { runCatching { Json.parseToJsonElement(it) as JsonObject }.getOrNull() }
            ?: return m.clock
        fun int(k: String) = (o[k] as? JsonPrimitive)?.intOrNull
        return ClockPlacement(
            int("style")?.coerceIn(0, 4) ?: m.clock.style,
            int("x")?.coerceIn(0, 466) ?: m.clock.x,
            int("y")?.coerceIn(0, 466) ?: m.clock.y,
            (o["color"] as? JsonPrimitive)?.contentOrNull?.takeIf { HEX.matches(it) } ?: m.clock.color,
        )
    }

    fun saveClock(id: String, c: ClockPlacement?) {
        val e = clockPrefs.edit()
        if (c == null) e.remove(id)
        else e.putString(id, """{"style":${c.style},"x":${c.x},"y":${c.y},"color":"${c.color}"}""")
        e.apply()
    }

    private fun readAsset(name: String) = ctx.assets.open("$ASSET_DIR/$name").use { String(it.readBytes(), Charsets.UTF_8) }

    private suspend fun entry(source: String, bundled: Boolean, file: String): FaceEntry? {
        val h = hash(source)
        val cached = index.getString(h, null)?.let { runCatching { FaceManifest.parse(it) }.getOrNull() }
        val m = cached ?: runCatching { FaceHost.inspect(source) }.getOrNull()?.also {
            index.edit().putString(h, it.raw).apply()
        } ?: return null
        return FaceEntry(m, bundled, file)
    }

    companion object {
        const val ASSET_DIR = "faces"
        private val HEX = Regex("^#[0-9a-fA-F]{6}$")

        fun hash(s: String) = hash(s.toByteArray())
        fun hash(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
            .joinToString("") { "%02x".format(it) }.take(32)
    }
}
