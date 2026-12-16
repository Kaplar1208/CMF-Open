package dev.cmfcompanion.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.cmfcompanion.watch.Link
import dev.cmfcompanion.watch.WatchHub
import dev.cmfcompanion.watch.WatchState

class WatchActions(
    val pair: () -> Unit,
    val connect: () -> Unit,
    val disconnect: () -> Unit,
    val forget: () -> Unit,
    val resetProbe: () -> Unit,
    val batterySettings: () -> Unit,
    val autostartSettings: () -> Unit,
    val appSettings: () -> Unit,
)

private fun Link.label() = when (this) {
    Link.IDLE -> "Desconectado"
    Link.CONNECTING -> "Conectando"
    Link.AWAITING_ACCEPT -> "Esperando aceptación en el reloj"
    Link.CONNECTED -> "Conectado"
    Link.RETRYING -> "Reconectando"
    Link.KEY_REJECTED -> "Clave rechazada"
}

/** Phase 2 "Reloj" screen: pairing, link state, the screen-off probe and HyperOS settings. */
@Composable
fun WatchScreen(actions: WatchActions, batteryExempt: () -> Boolean) {
    val state by WatchHub.state.collectAsState()
    val log by WatchHub.log.collectAsState()
    Surface(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { Text("CMF Companion", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(top = 24.dp)) }
            item { StatusCard(state, actions) }
            if (state.address != null) item { ProbeCard(state, actions) }
            item { SettingsCard(actions, batteryExempt()) }
            item { Text("Registro", style = MaterialTheme.typography.titleMedium) }
            items(log.asReversed().take(80)) { line ->
                Text(line, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
            }
        }
    }
}

@Composable
private fun StatusCard(state: WatchState, actions: WatchActions) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (state.address == null) {
                Text("Sin reloj emparejado", style = MaterialTheme.typography.titleMedium)
                Text("Antes de emparejar, desconecta el reloj de Nothing X: solo acepta un teléfono a la vez.")
                Button(onClick = actions.pair) { Text("Emparejar reloj") }
                return@Column
            }
            Text(state.name ?: "CMF Watch", style = MaterialTheme.typography.titleMedium)
            Text("${state.link.label()} · ${state.detail}")
            val facts = listOfNotNull(
                state.battery?.let { "Batería $it%" },
                state.firmware?.let { "Firmware $it" },
                state.address,
            )
            Text(facts.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when (state.link) {
                    Link.IDLE -> Button(onClick = actions.connect) { Text("Conectar") }
                    Link.KEY_REJECTED -> Button(onClick = actions.pair) { Text("Emparejar de nuevo") }
                    else -> OutlinedButton(onClick = actions.disconnect) { Text("Desconectar") }
                }
                TextButton(onClick = actions.forget) { Text("Olvidar reloj") }
            }
        }
    }
}

@Composable
private fun ProbeCard(state: WatchState, actions: WatchActions) {
    val p = state.probe
    val now = System.currentTimeMillis()
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Prueba con pantalla apagada", style = MaterialTheme.typography.titleMedium)
            Text("${p.minutes(now)} min · ${p.ticks} ticks · ${p.pauses} pausas · hueco máx. ${p.maxGapMs / 1000} s")
            Text("Reinicios del servicio: ${p.restarts}")
            Text("Botones: " + p.buttons.entries.joinToString { "${it.key} ${it.value}" }.ifEmpty { "ninguno" })
            Text("Último: ${state.lastButton ?: "—"}", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = actions.resetProbe) { Text("Reiniciar contadores") }
        }
    }
}

@Composable
private fun SettingsCard(actions: WatchActions, batteryExempt: Boolean) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Ajustes de HyperOS", style = MaterialTheme.typography.titleMedium)
            Text(
                "Para que el reloj siga conectado con la pantalla apagada: inicio automático activado, " +
                    "batería \"Sin restricciones\" y la app bloqueada en recientes.",
                style = MaterialTheme.typography.bodySmall,
            )
            HorizontalDivider()
            TextButton(onClick = actions.batterySettings) {
                Text(if (batteryExempt) "Batería: sin restricciones ✓" else "Quitar restricción de batería")
            }
            TextButton(onClick = actions.autostartSettings) { Text("Inicio automático") }
            TextButton(onClick = actions.appSettings) { Text("Ajustes de la app") }
        }
    }
}
