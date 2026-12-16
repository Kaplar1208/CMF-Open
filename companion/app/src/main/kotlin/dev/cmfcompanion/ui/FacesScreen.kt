package dev.cmfcompanion.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.cmfcompanion.faces.FaceEntry
import dev.cmfcompanion.faces.FaceManager
import dev.cmfcompanion.runtime.AppManifest
import dev.cmfcompanion.runtime.HttpRequest
import dev.cmfcompanion.runtime.SettingType
import dev.cmfcompanion.runtime.UrlConnectionHttp
import dev.cmfcompanion.runtime.face.ClockPlacement
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.text.DateFormat
import java.util.Date

@Composable
fun FacesScreen(pickScript: ((String) -> Unit) -> Unit) {
    val scope = rememberCoroutineScope()
    val st by FaceManager.state.collectAsState()
    var faces by remember { mutableStateOf<List<FaceEntry>?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }

    LaunchedEffect(reload) { faces = FaceManager.repo.list() }

    fun install(source: String) = scope.launch {
        message = try {
            val m = FaceManager.repo.install(source)
            reload++
            "Instalada: ${m.name} ${m.version}"
        } catch (e: Exception) {
            "No se pudo instalar: ${e.message}"
        }
    }

    val current = faces?.firstOrNull { it.manifest.id == selected }
    if (current != null) {
        BackHandler { selected = null }
        FaceDetail(current, st.activeId == current.manifest.id, onBack = { selected = null }, onChanged = { reload++ })
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item { Text("Carátulas", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(top = 24.dp)) }
        item { ActiveCard() }
        item {
            InstallCard(
                title = "Instalar una carátula (.js)",
                onUrl = { url ->
                    scope.launch {
                        message = "Descargando…"
                        runCatching { UrlConnectionHttp().fetch(HttpRequest(url, "GET", emptyMap(), null)) }
                            .onSuccess { r -> if (r.status in 200..299) install(r.body) else message = "HTTP ${r.status}" }
                            .onFailure { message = "No se pudo descargar: ${it.message}" }
                    }
                },
                onFile = { pickScript { install(it) } },
            )
        }
        message?.let { item { Text(it, style = MaterialTheme.typography.bodySmall) } }
        val list = faces
        if (list == null) {
            item { Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(); Text("  Leyendo carátulas…") } }
        } else {
            items(list, key = { it.manifest.id }) { e ->
                FaceRow(e, st.activeId == e.manifest.id) { selected = e.manifest.id }
            }
        }
    }
}

@Composable
private fun ActiveCard() {
    val st by FaceManager.state.collectAsState()
    var minutes by remember { mutableStateOf(FaceManager.repo.refreshMinutes.toString()) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (st.activeName == null) {
                Text("Ninguna carátula al día", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Elige una y ponla en el reloj: el teléfono la vuelve a dibujar cuando cambian sus datos.",
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                Text("En el reloj: ${st.activeName}", style = MaterialTheme.typography.titleMedium)
                val last = if (st.uploadedAt > 0) DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(st.uploadedAt)) else "nunca"
                Text("Última subida: $last" + if (st.pending) " · pendiente: el reloj no está conectado" else "", style = MaterialTheme.typography.bodySmall)
                st.busy?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                st.progress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
                st.lastError?.let { Text("Error: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = minutes,
                        onValueChange = { v ->
                            minutes = v.filter { it.isDigit() }.take(4)
                            minutes.toIntOrNull()?.let { FaceManager.repo.refreshMinutes = it }
                        },
                        label = { Text("Redibujar cada (min)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(onClick = { FaceManager.deactivate() }) { Text("Dejar de actualizar") }
                }
            }
        }
    }
}

@Composable
private fun FaceRow(e: FaceEntry, active: Boolean, onClick: () -> Unit) {
    val m = e.manifest
    Card(
        Modifier.fillMaxWidth().clickable(onClick = onClick),
        colors = if (active) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer) else CardDefaults.cardColors(),
    ) {
        Column(Modifier.padding(14.dp)) {
            Text(m.name + if (active) "  · en el reloj" else "", style = MaterialTheme.typography.titleMedium)
            Text(m.description, style = MaterialTheme.typography.bodySmall)
            val tags = listOfNotNull(
                m.version,
                if (e.bundled) "incluida" else "instalada",
                if (m.isLive) "en vivo" else null,
                m.author,
            )
            Text(tags.joinToString(" · "), style = MaterialTheme.typography.labelSmall)
        }
    }
}

private val HEX = Regex("^#[0-9a-fA-F]{6}$")

private fun colorOf(hex: String): Color? =
    if (HEX.matches(hex)) Color(0xff000000 or hex.substring(1).toLong(16)) else null

@Composable
private fun FaceDetail(e: FaceEntry, active: Boolean, onBack: () -> Unit, onChanged: () -> Unit) {
    val m = e.manifest
    val scope = rememberCoroutineScope()
    val repo = FaceManager.repo
    val st by FaceManager.state.collectAsState()
    var message by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<Bitmap?>(null) }
    var previewKey by remember { mutableIntStateOf(0) }
    val values = remember(m.id) {
        mutableStateMapOf<String, String>().apply {
            val saved = repo.settings(m.id)
            m.settings.forEach { s -> put(s.key, text(m.resolveSettings(saved)[s.key])) }
        }
    }
    val clock = remember(m.id) {
        val c = repo.clock(m)
        mutableStateMapOf("style" to c.style.toString(), "x" to c.x.toString(), "y" to c.y.toString(), "color" to c.color)
    }

    fun collect(): Map<String, JsonElement> = m.settings.associate { s ->
        val v = values[s.key].orEmpty()
        s.key to when (s.type) {
            SettingType.BOOLEAN -> JsonPrimitive(v == "true")
            SettingType.NUMBER -> v.replace(',', '.').toDoubleOrNull()?.let { d ->
                if (d == Math.floor(d) && kotlin.math.abs(d) < 1e15) JsonPrimitive(d.toLong()) else JsonPrimitive(d)
            } ?: AppManifest.defaultOf(s)
            SettingType.COLOR -> if (HEX.matches(v)) JsonPrimitive(v.lowercase()) else AppManifest.defaultOf(s)
            else -> JsonPrimitive(v)
        }
    }

    fun clockOf(): ClockPlacement = ClockPlacement(
        clock["style"]?.toIntOrNull()?.coerceIn(0, 4) ?: m.clock.style,
        clock["x"]?.toIntOrNull()?.coerceIn(0, 466) ?: m.clock.x,
        clock["y"]?.toIntOrNull()?.coerceIn(0, 466) ?: m.clock.y,
        clock["color"]?.takeIf { HEX.matches(it) } ?: m.clock.color,
    )

    LaunchedEffect(m.id, previewKey) {
        message = null
        preview = runCatching { FaceManager.preview(m.id, collect(), clockOf()) }
            .onFailure { message = "No se pudo dibujar: ${it.message}" }
            .getOrNull()
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 16.dp)) {
                TextButton(onClick = onBack) { Text("← Carátulas") }
            }
        }
        item {
            Text(m.name, style = MaterialTheme.typography.headlineSmall)
            Text(m.description)
            Text(
                listOfNotNull("v${m.version}", m.author, m.live?.let { "en vivo: $it" }).joinToString(" · "),
                style = MaterialTheme.typography.labelSmall,
            )
        }
        item {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                val bmp = preview
                if (bmp == null) {
                    Box(Modifier.size(260.dp).clip(CircleShape).background(Color.Black), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                } else {
                    Image(bmp.asImageBitmap(), contentDescription = "Vista previa", modifier = Modifier.size(260.dp))
                }
            }
            Text(
                "La hora la dibuja el reloj; aquí se ve aproximada. Muévela abajo y pulsa Vista previa.",
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            )
        }
        if (m.settings.isNotEmpty()) {
            item { Text("Ajustes", style = MaterialTheme.typography.titleMedium) }
            items(m.settings, key = { it.key }) { s ->
                when (s.type) {
                    SettingType.BOOLEAN -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(checked = values[s.key] == "true", onCheckedChange = { values[s.key] = it.toString(); previewKey++ })
                        Text("  ${s.label}")
                    }
                    SettingType.COLOR -> ColorField(s.label, values[s.key].orEmpty(), s.help) { values[s.key] = it }
                    else -> OutlinedTextField(
                        value = values[s.key].orEmpty(),
                        onValueChange = { values[s.key] = it },
                        label = { Text(s.label) },
                        supportingText = s.help?.let { h -> { Text(h) } },
                        singleLine = s.type != SettingType.TEXTAREA,
                        keyboardOptions = if (s.type == SettingType.NUMBER) KeyboardOptions(keyboardType = KeyboardType.Decimal) else KeyboardOptions.Default,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        item { Text("Hora del reloj", style = MaterialTheme.typography.titleMedium) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Estilo")
                for (i in 0..4) {
                    FilterChip(selected = clock["style"] == i.toString(), onClick = { clock["style"] = i.toString(); previewKey++ }, label = { Text("$i") })
                }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (k in listOf("x", "y")) {
                    OutlinedTextField(
                        value = clock[k].orEmpty(),
                        onValueChange = { v -> clock[k] = v.filter { it.isDigit() }.take(3) },
                        label = { Text(k.uppercase()) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
        item { ColorField("Color de la hora", clock["color"].orEmpty(), null) { clock["color"] = it } }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { previewKey++ }) { Text("Vista previa") }
                Button(
                    enabled = st.busy == null,
                    onClick = {
                        repo.saveSettings(m.id, collect())
                        repo.saveClock(m.id, clockOf().takeIf { it != m.clock })
                        previewKey++
                        scope.launch {
                            message = try {
                                FaceManager.activate(m.id)
                                if (FaceManager.state.value.pending) "Guardada; se subirá cuando el reloj se conecte" else "En el reloj"
                            } catch (ex: Exception) {
                                "No se pudo poner: ${ex.message}"
                            }
                            onChanged()
                        }
                    },
                ) { Text(if (active) "Guardar y actualizar" else "Poner en el reloj") }
            }
        }
        if (active) {
            st.busy?.let { item { Text(it, style = MaterialTheme.typography.bodySmall) } }
            st.progress?.let { item { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) } }
        }
        message?.let { item { Text(it, style = MaterialTheme.typography.bodySmall) } }
        item { HorizontalDivider() }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { repo.saveClock(m.id, null); clock["style"] = m.clock.style.toString(); clock["x"] = m.clock.x.toString(); clock["y"] = m.clock.y.toString(); clock["color"] = m.clock.color }) {
                    Text("Hora en su sitio original")
                }
                if (!e.bundled) TextButton(onClick = {
                    scope.launch {
                        if (active) FaceManager.deactivate()
                        repo.uninstall(m.id)
                        onChanged()
                        onBack()
                    }
                }) { Text("Desinstalar") }
            }
        }
    }
}

@Composable
private fun ColorField(label: String, value: String, help: String?, onChange: (String) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(36.dp).clip(CircleShape).background(colorOf(value) ?: Color.Transparent))
        OutlinedTextField(
            value = value,
            onValueChange = { v -> onChange(v.trim().take(7)) },
            label = { Text(label) },
            supportingText = { Text(help ?: "#rrggbb") },
            isError = !HEX.matches(value),
            singleLine = true,
            modifier = Modifier.weight(1f),
        )
    }
}
