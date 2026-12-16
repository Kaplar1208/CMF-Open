package dev.cmfcompanion.runtime

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** Records every screen call as a readable line. */
class FakeScreen : AppScreen {
    val calls = CopyOnWriteArrayList<String>()
    override suspend fun status(line1: String, line2: String, playing: Boolean) { calls += "status $line1 | $line2" }
    override suspend fun card(title: String, body: String) { calls += "card $title | $body" }
    override suspend fun ticker(value: String, tempC: Int) { calls += "ticker $value $tempC" }
    override suspend fun menu(rows: List<Pair<String, String>>) { calls += "menu ${rows.size}" }
    override suspend fun buzz() { calls += "buzz" }
    fun last(prefix: String) = calls.lastOrNull { it.startsWith(prefix) }
}

class MemStorage : AppStorage {
    val data = ConcurrentHashMap<String, MutableMap<String, String>>()
    override fun loadAll(appId: String): Map<String, String> = data[appId]?.toMap() ?: emptyMap()
    override fun put(appId: String, key: String, json: String) {
        val m = data.getOrPut(appId) { ConcurrentHashMap() }
        if (json.isEmpty()) m.remove(key) else m[key] = json
    }
}

class LogSink {
    val lines = CopyOnWriteArrayList<String>()
    val fn: (String, String) -> Unit = { level, text -> lines += "$level $text" }
    fun errors() = lines.filter { it.startsWith("error") }
}

/** The repo root, found from the module's working directory. */
val REPO: File by lazy {
    generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "web/public/apps").isDirectory }
}
