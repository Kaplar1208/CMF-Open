package dev.cmfcompanion.apps

import android.content.Context
import dev.cmfcompanion.runtime.AppHost
import dev.cmfcompanion.runtime.AppManifest
import dev.cmfcompanion.runtime.AppStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.security.MessageDigest

/** An app the phone can run: bundled in the APK (`assets/apps`) or installed by the user. */
data class AppEntry(val manifest: AppManifest, val bundled: Boolean, val file: String)

/**
 * Where apps, their settings and their `watch.storage` live.
 * - Bundled apps: `assets/apps/<name>.js` (the web store plus `companion/apps`, copied at build).
 * - Installed apps: `filesDir/apps/<id>.js`; an installed app hides a bundled one with its id.
 * - Settings: prefs `app_settings`, one JSON object per app id.
 * - Storage: prefs `appdata_<id>`, one JSON value per key.
 * Manifests are cached by source hash (prefs `app_index`) so listing does not run QuickJS.
 */
class AppRepository(context: Context) : AppStorage {
    private val ctx = context.applicationContext
    private val dir = File(ctx.filesDir, "apps").apply { mkdirs() }
    private val settingsPrefs = ctx.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
    private val index = ctx.getSharedPreferences("app_index", Context.MODE_PRIVATE)
    private val state = ctx.getSharedPreferences("apps", Context.MODE_PRIVATE)

    var activeId: String?
        get() = state.getString("active", null)
        set(v) = state.edit().putString("active", v).apply()

    suspend fun list(): List<AppEntry> = withContext(Dispatchers.IO) {
        val bundled = ctx.assets.list(ASSET_DIR).orEmpty().filter { it.endsWith(".js") }.mapNotNull { name ->
            entry(readAsset(name), bundled = true, file = name)
        }
        val installed = dir.listFiles { f -> f.extension == "js" }.orEmpty().mapNotNull { f ->
            entry(f.readText(), bundled = false, file = f.name)
        }
        val ids = installed.map { it.manifest.id }.toSet()
        (installed + bundled.filter { it.manifest.id !in ids }).sortedBy { it.manifest.name.lowercase() }
    }

    suspend fun find(id: String): Pair<AppEntry, String>? = withContext(Dispatchers.IO) {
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

    /** Checks the source (manifest included) and saves it as `<id>.js`. Throws on bad apps. */
    suspend fun install(source: String): AppManifest {
        val m = AppHost.inspect(source)
        withContext(Dispatchers.IO) {
            File(dir, "${m.id}.js").writeText(source)
            index.edit().putString(hash(source), m.raw).apply()
        }
        return m
    }

    /** Removes an installed app (a bundled one with the same id shows again). */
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

    fun clearData(id: String) {
        ctx.getSharedPreferences("appdata_$id", Context.MODE_PRIVATE).edit().clear().apply()
    }

    override fun loadAll(appId: String): Map<String, String> =
        ctx.getSharedPreferences("appdata_$appId", Context.MODE_PRIVATE).all
            .mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap()

    override fun put(appId: String, key: String, json: String) {
        val p = ctx.getSharedPreferences("appdata_$appId", Context.MODE_PRIVATE).edit()
        if (json.isEmpty()) p.remove(key) else p.putString(key, json)
        p.apply()
    }

    private fun readAsset(name: String) = ctx.assets.open("$ASSET_DIR/$name").use { String(it.readBytes(), Charsets.UTF_8) }

    private suspend fun entry(source: String, bundled: Boolean, file: String): AppEntry? {
        val h = hash(source)
        val cached = index.getString(h, null)?.let { runCatching { AppManifest.parse(it) }.getOrNull() }
        val m = cached ?: runCatching { AppHost.inspect(source) }.getOrNull()?.also {
            index.edit().putString(h, it.raw).apply()
        } ?: return null
        return AppEntry(m, bundled, file)
    }

    private fun hash(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
        .joinToString("") { "%02x".format(it) }.take(32)

    companion object {
        const val ASSET_DIR = "apps"
    }
}
