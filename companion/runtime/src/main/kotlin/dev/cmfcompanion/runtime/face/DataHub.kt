package dev.cmfcompanion.runtime.face

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Values that apps publish with `watch.publish(key, value)` for faces to draw
 * (`env.data[appId][key]`). [version] moves only when a value really changes, so a face that
 * re-renders on it is not redrawn by apps that publish the same thing every tick.
 */
class DataHub {
    private val values = LinkedHashMap<String, LinkedHashMap<String, JsonElement>>()
    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version.asStateFlow()

    /** [json] empty removes the key. Invalid JSON is ignored. */
    @Synchronized
    fun put(appId: String, key: String, json: String) {
        val app = values.getOrPut(appId) { LinkedHashMap() }
        val changed = if (json.isEmpty()) {
            app.remove(key) != null
        } else {
            val v = runCatching { Json.parseToJsonElement(json) }.getOrNull() ?: return
            app.put(key, v) != v
        }
        if (app.isEmpty()) values.remove(appId)
        if (changed) _version.value++
    }

    @Synchronized
    fun snapshot(): JsonObject = JsonObject(values.mapValues { (_, m) -> JsonObject(LinkedHashMap(m)) })

    /** Replaces every value with a [snapshot] saved earlier (across restarts). */
    @Synchronized
    fun restore(snapshot: JsonObject) {
        values.clear()
        for ((app, m) in snapshot) {
            val o = m as? JsonObject ?: continue
            values[app] = LinkedHashMap(o)
        }
        _version.value++
    }
}
