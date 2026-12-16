package dev.cmfcompanion.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.cmfcompanion.apps.AndroidLocation
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.cmfcompanion.apps.AppEntry
import dev.cmfcompanion.apps.AppManager
import dev.cmfcompanion.runtime.AppManifest
import dev.cmfcompanion.runtime.HttpRequest
import dev.cmfcompanion.runtime.SettingType
import dev.cmfcompanion.runtime.UrlConnectionHttp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** Bottom tabs: the watch link, the JS apps and the watch faces. */
@Composable
fun CompanionRoot(actions: WatchActions, batteryExempt: () -> Boolean, pickScript: ((String) -> Unit) -> Unit) {
    var tab by remember { mutableIntStateOf(0) }
    Scaffold(
        bottomBar = {
            NavigationBar {
                NavigationBarItem(selected = tab == 0, onClick = { tab = 0 }, icon = { Text("⌚") }, label = { Text("Reloj") })
                NavigationBarItem(selected = tab == 1, onClick = { tab = 1 }, icon = { Text("▦") }, label = { Text("Apps") })
                NavigationBarItem(selected = tab == 2, onClick = { tab = 2 }, icon = { Text("◐") }, label = { Text("Carátulas") })
            }
        },
    ) { pad ->
        Surface(Modifier.fillMaxSize().padding(pad)) {
            when (tab) {
                0 -> WatchScreen(actions, batteryExempt)
                1 -> AppsScreen(pickScript)
                else -> FacesScreen(pickScript)
            }
        }
    }
}

@Composable
fun AppsScreen(pickScript: ((String) -> Unit) -> Unit) {
    val scope = rememberCoroutineScope()
    val running by AppManager.state.collectAsState()
    var apps by remember { mutableStateOf<List<AppEntry>?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }

    LaunchedEffect(reload) { apps = AppManager.repo.list() }

    fun install(source: String) = scope.launch {
        message = try {
            val m = AppManager.repo.install(source)
            reload++
            "Instalada: ${m.name} ${m.version}"
        } catch (e: Exception) {
            "No se pudo instalar: ${e.message}"
        }
    }

    val current = apps?.firstOrNull { it.manifest.id == selected }
    if (current != null) {
        BackHandler { selected = null }
        AppDetail(current, running.runningId == current.manifest.id, onBack = { selected = null }, onChanged = { reload++ })
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item { Text("Apps del reloj", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(top = 24.dp)) }
        item { RunningCard(running.runningName, running.errors, running.lastError) { scope.launch { AppManager.stop() } } }
        item { InstallCard(onUrl = { url ->
            scope.launch {
                message = "Descargando…"
                runCatching { UrlConnectionHttp().fetch(HttpRequest(url, "GET", emptyMap(), null)) }
                    .onSuccess { r -> if (r.status in 200..299) install(r.body) else message = "HTTP ${r.status}" }
                    .onFailure { message = "No se pudo descargar: ${it.message}" }
            }
        }, onFile = { pickScript { install(it) } }) }
        message?.let { item { Text(it, style = MaterialTheme.typography.bodySmall) } }
        val list = apps
        if (list == null) {
            item { Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(); Text("  Leyendo apps…") } }
        } else {
            items(list, key = { it.manifest.id }) { e ->
                AppRow(e, running.runningId == e.manifest.id) { selected = e.manifest.id }
            }
        }
    }
}

@Composable
private fun RunningCard(name: String?, errors: Int, lastError: String?, onStop: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (name == null) {
                Text("Ninguna app en el reloj", style = MaterialTheme.typography.titleMedium)
                Text("Sin app, la pantalla de música muestra la prueba de conexión.", style = MaterialTheme.typography.bodySmall)
            } else {
                Text("En el reloj: $name", style = MaterialTheme.typography.titleMedium)
                if (errors > 0) Text("$errors errores · ${lastError ?: ""}", style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = onStop) { Text("Detener") }
            }
        }
    }
}

@Composable
internal fun InstallCard(onUrl: (String) -> Unit, onFile: () -> Unit, title: String = "Instalar una app (.js)") {
    var url by remember { mutableStateOf("") }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(
                value = url, onValueChange = { url = it }, singleLine = true, label = { Text("URL") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { onUrl(url.trim()) }, enabled = url.startsWith("http")) { Text("Desde URL") }
                OutlinedButton(onClick = onFile) { Text("Desde archivo") }
            }
        }
    }
}

@Composable
private fun AppRow(e: AppEntry, running: Boolean, onClick: () -> Unit) {
    val m = e.manifest
    Card(
        Modifier.fillMaxWidth().clickable(onClick = onClick),
        colors = if (running) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer) else CardDefaults.cardColors(),
    ) {
        Column(Modifier.padding(14.dp)) {
            Text("${m.icon ?: "•"}  ${m.name}" + if (running) "  · en el reloj" else "", style = MaterialTheme.typography.titleMedium)
            Text(m.description, style = MaterialTheme.typography.bodySmall)
            val tags = listOfNotNull(
                m.version,
                if (e.bundled) "incluida" else "instalada",
                if ("network" in m.permissions) "usa internet" else null,
                if ("location" in m.permissions) "usa ubicación" else null,
            )
            Text(tags.joinToString(" · "), style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun AppDetail(e: AppEntry, running: Boolean, onBack: () -> Unit, onChanged: () -> Unit) {
    val m = e.manifest
    val scope = rememberCoroutineScope()
    val repo = AppManager.repo
    var message by remember { mutableStateOf<String?>(null) }
    val values = remember(m.id) {
        mutableStateMapOf<String, String>().apply {
            val saved = repo.settings(m.id)
            m.settings.forEach { s -> put(s.key, text(m.resolveSettings(saved)[s.key])) }
            // The current item of a list may also change on the watch (the app keeps it in its
            // storage under the same key): show that one.
            val stored = repo.loadAll(m.id)
            m.settings.mapNotNull { it.select }.forEach { k -> stored[k]?.toDoubleOrNull()?.let { put(k, it.toInt().toString()) } }
        }
    }

    fun collect(): Map<String, JsonElement> = m.settings.associate { s ->
        val v = values[s.key].orEmpty()
        s.key to when (s.type) {
            SettingType.BOOLEAN -> JsonPrimitive(v == "true")
            SettingType.NUMBER -> v.replace(',', '.').toDoubleOrNull()?.let { d ->
                if (d == Math.floor(d) && kotlin.math.abs(d) < 1e15) JsonPrimitive(d.toLong()) else JsonPrimitive(d)
            } ?: AppManifest.defaultOf(s)
            else -> JsonPrimitive(v)
        }
    }

    /** Settings, plus each list's current item into the app's storage (where the app reads it). */
    fun save() {
        repo.saveSettings(m.id, collect())
        m.settings.mapNotNull { it.select }.forEach { k ->
            values[k]?.toDoubleOrNull()?.let { repo.put(m.id, k, it.toInt().toString()) }
        }
    }

    fun saveAndStart() {
        scope.launch {
            // Stop first: a running app would write its own copy of the storage back.
            if (running) AppManager.stop()
            save()
            message = try {
                AppManager.start(m.id)
                if (running) "Reiniciada con los ajustes nuevos" else "En el reloj"
            } catch (ex: Exception) {
                "No arrancó: ${ex.message}"
            }
        }
    }

    // Number settings that a list uses for its current item: the list editor sets them.
    val selectTargets = m.settings.mapNotNull { it.select }.toSet()

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 16.dp)) {
                TextButton(onClick = onBack) { Text("← Apps") }
            }
        }
        item {
            Text("${m.icon ?: ""} ${m.name}", style = MaterialTheme.typography.headlineSmall)
            Text(m.description)
            Text(
                listOfNotNull("v${m.version}", m.author, if ("network" in m.permissions) "usa internet" else null).joinToString(" · "),
                style = MaterialTheme.typography.labelSmall,
            )
        }
        if ("location" in m.permissions) item { LocationCard() }
        items(m.records, key = { "rec-" + it.key }) { r -> RecordsCard(m.id, r, running) }
        if (m.buttons.isNotEmpty()) item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    Text("Botones", style = MaterialTheme.typography.titleSmall)
                    m.buttons.forEach { (b, what) -> Text("$b: $what", style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
        if (m.settings.isNotEmpty()) {
            item { Text("Ajustes", style = MaterialTheme.typography.titleMedium) }
            items(m.settings.filter { it.key !in selectTargets }, key = { it.key }) { s ->
                when (s.type) {
                    SettingType.LIST -> ListSetting(
                        label = s.label,
                        help = s.help,
                        text = values[s.key].orEmpty(),
                        selected = s.select?.let { k -> values[k]?.toDoubleOrNull()?.toInt() ?: 0 },
                        onChange = { t, sel ->
                            values[s.key] = t
                            val k = s.select
                            if (k != null && sel != null) values[k] = sel.toString()
                        },
                        // Choosing the current item applies at once: it is the quick action.
                        onSelect = { i ->
                            values[s.select!!] = i.toString()
                            if (running) saveAndStart() else save()
                        },
                    )
                    SettingType.BOOLEAN -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(checked = values[s.key] == "true", onCheckedChange = { values[s.key] = it.toString() })
                        Text("  ${s.label}")
                    }
                    else -> OutlinedTextField(
                        value = values[s.key].orEmpty(),
                        onValueChange = { values[s.key] = it },
                        label = { Text(s.label) },
                        supportingText = s.help?.let { h -> { Text(h) } },
                        singleLine = s.type != SettingType.TEXTAREA,
                        minLines = if (s.type == SettingType.TEXTAREA) 3 else 1,
                        keyboardOptions = if (s.type == SettingType.NUMBER) {
                            KeyboardOptions(keyboardType = KeyboardType.Decimal)
                        } else {
                            KeyboardOptions.Default
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { saveAndStart() }) { Text(if (running) "Guardar y reiniciar" else "Guardar y ejecutar") }
                if (running) OutlinedButton(onClick = { scope.launch { AppManager.stop(); message = "Detenida" } }) { Text("Detener") }
            }
        }
        message?.let { item { Text(it, style = MaterialTheme.typography.bodySmall) } }
        item { HorizontalDivider() }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = {
                    // A running app would write its in-memory copy back: stop it around the clear.
                    scope.launch {
                        if (running) AppManager.stop()
                        repo.clearData(m.id)
                        if (running) runCatching { AppManager.start(m.id) }
                        message = "Datos borrados"
                    }
                }) { Text("Borrar datos de la app") }
                if (!e.bundled) TextButton(onClick = {
                    scope.launch {
                        if (running) AppManager.stop()
                        repo.uninstall(m.id)
                        onChanged()
                        onBack()
                    }
                }) { Text("Desinstalar") }
            }
        }
    }
}

internal fun text(v: JsonElement?): String {
    val p = v as? JsonPrimitive ?: return ""
    p.booleanOrNull?.let { return it.toString() }
    return p.contentOrNull ?: ""
}

/**
 * Location for apps with permissions: ['location']. Two steps, as Android requires: location
 * while in use, then "Permitir todo el tiempo" (the apps run in the service with the screen off).
 */
@Composable
private fun LocationCard() {
    val ctx = LocalContext.current
    var fg by remember { mutableStateOf(AndroidLocation.foreground(ctx)) }
    var bg by remember { mutableStateOf(AndroidLocation.background(ctx)) }
    val bgLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        bg = AndroidLocation.background(ctx)
    }
    val fgLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        fg = AndroidLocation.foreground(ctx)
        bg = AndroidLocation.background(ctx)
    }
    // Back from the system settings page: read the permissions again.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) {
                fg = AndroidLocation.foreground(ctx)
                bg = AndroidLocation.background(ctx)
            }
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Ubicación", style = MaterialTheme.typography.titleSmall)
            Text(
                when {
                    fg && bg -> "Permitida siempre: la app usa la ubicación del teléfono."
                    fg -> "Solo con la app abierta: con la pantalla apagada no se actualiza. Elige «Permitir todo el tiempo»."
                    else -> "Sin permiso: la app usa la latitud y longitud de los ajustes."
                },
                style = MaterialTheme.typography.bodySmall,
            )
            if (!fg) {
                Button(onClick = {
                    fgLauncher.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION))
                }) { Text("Permitir ubicación") }
            } else if (!bg && Build.VERSION.SDK_INT >= 29) {
                Button(onClick = { bgLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION) }) {
                    Text("Permitir todo el tiempo")
                }
            }
        }
    }
}
