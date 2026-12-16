package dev.cmfcompanion.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.cmfcompanion.apps.AppManager
import dev.cmfcompanion.runtime.RecordSpec
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * Items an app keeps in `watch.storage[spec.key]` (manifest `records`), newest first, each with a
 * delete button. A running app keeps its storage in memory: it is stopped before the write and
 * started again after it (otherwise its next write would bring the item back).
 */
@Composable
internal fun RecordsCard(appId: String, spec: RecordSpec, running: Boolean) {
    val repo = AppManager.repo
    val scope = rememberCoroutineScope()
    var version by remember { mutableIntStateOf(0) }
    var showAll by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<JsonObject?>(null) }

    fun load(): List<JsonObject> = runCatching {
        (Json.parseToJsonElement(repo.loadAll(appId)[spec.key] ?: "[]") as JsonArray).filterIsInstance<JsonObject>()
    }.getOrDefault(emptyList())

    val all = remember(version) { load() } // re-read after a delete
    val shown = all.asReversed().let { if (showAll) it else it.take(10) }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("${spec.label} (${all.size})", style = MaterialTheme.typography.titleSmall)
            if (all.isEmpty()) Text("Ninguna todavía", style = MaterialTheme.typography.bodySmall)
            shown.forEach { item ->
                val (title, detail) = spec.describe(item)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                        Text(title, style = MaterialTheme.typography.bodyMedium)
                        if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = { confirm = item }) { Text("Borrar") }
                }
            }
            if (all.size > 10) {
                TextButton(onClick = { showAll = !showAll }) { Text(if (showAll) "Ver menos" else "Ver todas") }
            }
        }
    }

    confirm?.let { item ->
        val (title, detail) = spec.describe(item)
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("¿Borrar este registro?") },
            text = { Text("$title\n$detail\n\nSolo se borra del teléfono; si ya se subió a otro servicio, allí sigue.") },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    scope.launch {
                        if (running) AppManager.stop()
                        // Match by id when there is one; else by content.
                        val id = item["id"]
                        val rest = load().filterNot { if (id != null) it["id"] == id else it == item }
                        repo.put(appId, spec.key, JsonArray(rest).toString())
                        version++
                        if (running) runCatching { AppManager.start(appId) }
                    }
                }) { Text("Borrar") }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancelar") } },
        )
    }
}
