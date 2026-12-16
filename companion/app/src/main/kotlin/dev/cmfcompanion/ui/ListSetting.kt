package dev.cmfcompanion.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Items of a `list` setting: one per line, blank lines dropped. */
internal fun listItems(text: String): List<String> = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }

/**
 * Editor for a `list` setting: add, rename (tap the name), reorder and delete. With [selected]
 * not null, a radio marks the current item and [onSelect] reports it.
 */
@Composable
internal fun ListSetting(
    label: String,
    help: String?,
    text: String,
    selected: Int?,
    onChange: (text: String, selected: Int?) -> Unit,
    onSelect: (Int) -> Unit = {},
) {
    val items = listItems(text)
    var editing by remember { mutableStateOf<Int?>(null) }
    var draft by remember { mutableStateOf("") }
    var adding by remember { mutableStateOf("") }

    fun emit(list: List<String>, sel: Int?) =
        onChange(list.joinToString("\n"), sel?.coerceIn(0, (list.size - 1).coerceAtLeast(0)))

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, style = MaterialTheme.typography.titleSmall)
            help?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            if (items.isEmpty()) Text("Sin elementos todavía", style = MaterialTheme.typography.bodySmall)
            items.forEachIndexed { i, item ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (selected != null) {
                        RadioButton(selected = i == selected, onClick = { onSelect(i) })
                    }
                    Text(
                        item,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).clickable { draft = item; editing = i }.padding(vertical = 10.dp),
                    )
                    TextButton(enabled = i > 0, onClick = {
                        val l = items.toMutableList().apply { add(i - 1, removeAt(i)) }
                        emit(l, selected?.let { s -> if (s == i) i - 1 else if (s == i - 1) i else s })
                    }) { Text("↑") }
                    TextButton(enabled = i < items.size - 1, onClick = {
                        val l = items.toMutableList().apply { add(i + 1, removeAt(i)) }
                        emit(l, selected?.let { s -> if (s == i) i + 1 else if (s == i + 1) i else s })
                    }) { Text("↓") }
                    TextButton(onClick = {
                        val l = items.toMutableList().apply { removeAt(i) }
                        emit(l, selected?.let { s -> if (s > i) s - 1 else s })
                    }) { Text("✕") }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = adding,
                    onValueChange = { adding = it.replace('\n', ' ') },
                    label = { Text("Nuevo") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                TextButton(enabled = adding.isNotBlank(), onClick = {
                    emit(items + adding.trim(), selected)
                    adding = ""
                }) { Text("Agregar") }
            }
        }
    }

    editing?.let { i ->
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text("Cambiar nombre") },
            text = {
                OutlinedTextField(value = draft, onValueChange = { draft = it.replace('\n', ' ') }, singleLine = true)
            },
            confirmButton = {
                TextButton(enabled = draft.isNotBlank(), onClick = {
                    emit(items.toMutableList().apply { set(i, draft.trim()) }, selected)
                    editing = null
                }) { Text("Guardar") }
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("Cancelar") } },
        )
    }
}
