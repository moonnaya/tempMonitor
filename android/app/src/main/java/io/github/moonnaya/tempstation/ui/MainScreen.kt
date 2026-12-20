package io.github.moonnaya.tempstation.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.moonnaya.tempstation.data.SensorKey
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay

/** Rango mínimo del eje Y por medida: por debajo, el ruido del sensor se vería como grandes picos. */
private val MIN_SPAN = mapOf("temperature" to 1.0, "humidity" to 2.0, "pressure" to 1.0)

@Composable
fun MainScreen(viewModel: MainViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val dark = isSystemInDarkTheme()

    // Reloj que hace avanzar la ventana en directo aunque no lleguen datos.
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            now = System.currentTimeMillis()
        }
    }
    val windowMs = state.windowMinutes * 60_000L
    val toTs = state.viewEnd ?: now
    val fromTs = toTs - windowMs
    val visible = state.visibleSensorKeys

    Scaffold { padding ->
        Column(
            Modifier
                .padding(padding)
                .padding(16.dp)
                .fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Header(live = state.live)

            if (state.metrics.isNotEmpty()) {
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    state.metrics.forEachIndexed { i, metric ->
                        SegmentedButton(
                            selected = metric == state.selected,
                            onClick = { viewModel.selectMetric(metric) },
                            shape = SegmentedButtonDefaults.itemShape(i, state.metrics.size),
                        ) { Text(metric.label) }
                    }
                }
            }

            if (visible.size == 1) CurrentValue(state, visible.single(), toTs)

            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                viewModel.windowOptions.forEach { minutes ->
                    FilterChip(
                        selected = minutes == state.windowMinutes,
                        onClick = { viewModel.selectWindow(minutes) },
                        label = { Text(windowLabel(minutes)) },
                    )
                }
            }

            RangeBar(state.following, fromTs, toTs, onGoLive = viewModel::goLive)

            if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }

            LineChart(
                lines = visible.map { key ->
                    ChartLine(StationPalette.color(state.colorSlots.getValue(key), dark), state.series[key].orEmpty())
                },
                fromTs = fromTs,
                toTs = toTs,
                minSpan = MIN_SPAN[state.selected?.key] ?: 1.0,
                // Arrastrar hacia la derecha muestra el pasado
                onPan = { fraction -> viewModel.pan((-fraction * windowMs).toLong()) },
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            )

            if (visible.size > 1) Legend(state, visible, toTs, dark)
        }
    }
}

@Composable
private fun Header(live: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("TempStation", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
        Box(
            Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(if (live) Color(0xFF2E7D32) else MaterialTheme.colorScheme.outline),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            if (live) "En directo" else "Reconectando…",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** En directo, una pista de que se puede arrastrar; en el pasado, qué rango se ve y cómo volver. */
@Composable
private fun RangeBar(following: Boolean, fromTs: Long, toTs: Long, onGoLive: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(40.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            if (following) "Arrastra la gráfica para ver el histórico" else rangeLabel(fromTs, toTs),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        if (!following) TextButton(onClick = onGoLive) { Text("Ahora ›") }
    }
}

/** Con un solo sensor: "placa - sensor" y su último valor visible en grande. */
@Composable
private fun CurrentValue(state: UiState, key: SensorKey, toTs: Long) {
    val metric = state.selected ?: return
    Column {
        Text(state.label(key), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            text = formatValue(lastValue(state, key, toTs), metric.unit),
            style = MaterialTheme.typography.displayMedium,
        )
    }
}

/**
 * Debajo de la gráfica, dos sensores por fila: color, "placa - sensor", último valor visible (el del borde
 * derecho de la ventana) y, si la placa está caída, "desconectada".
 */
@Composable
private fun Legend(state: UiState, keys: List<SensorKey>, toTs: Long, dark: Boolean) {
    val unit = state.selected?.unit ?: ""
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        keys.chunked(2).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                row.forEach { key ->
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(width = 16.dp, height = 4.dp)
                                .clip(CircleShape)
                                .background(StationPalette.color(state.colorSlots.getValue(key), dark)),
                        )
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text(
                                state.label(key),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,  // con IDs largos ("esp32-… - i2c1") el sensor no debe quedar cortado
                                overflow = TextOverflow.Ellipsis,
                            )
                            Row(verticalAlignment = Alignment.Bottom) {
                                Text(formatValue(lastValue(state, key, toTs), unit), style = MaterialTheme.typography.titleMedium)
                                if (state.online[key.deviceId] != true) {
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        "desconectada",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.padding(bottom = 2.dp),
                                    )
                                }
                            }
                        }
                    }
                }
                // Fila impar: hueco para que la última entrada mantenga media anchura
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

private fun lastValue(state: UiState, key: SensorKey, toTs: Long): Double? =
    state.series[key]?.lastOrNull { it.ts <= toTs }?.value

private fun formatValue(value: Double?, unit: String): String =
    if (value != null) String.format(Locale.getDefault(), "%.1f %s", value, unit) else "— $unit"

private fun rangeLabel(fromTs: Long, toTs: Long): String {
    val day = SimpleDateFormat("EEE d MMM", Locale.getDefault())
    val time = SimpleDateFormat("HH:mm", Locale.getDefault())
    val fromDay = day.format(Date(fromTs))
    val toDay = day.format(Date(toTs))
    return if (fromDay == toDay) "$fromDay, ${time.format(Date(fromTs))} – ${time.format(Date(toTs))}"
    else "$fromDay ${time.format(Date(fromTs))} – $toDay ${time.format(Date(toTs))}"
}

private fun windowLabel(minutes: Int): String =
    if (minutes < 60) "$minutes min" else "${minutes / 60} h"
