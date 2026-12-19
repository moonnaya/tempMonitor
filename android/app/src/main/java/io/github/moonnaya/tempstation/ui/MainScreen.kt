package io.github.moonnaya.tempstation.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import java.util.Locale

/** Rango mínimo del eje Y por medida: por debajo, el ruido del sensor se vería como grandes picos. */
private val MIN_SPAN = mapOf("temperature" to 1.0, "humidity" to 2.0, "pressure" to 1.0)

@Composable
fun MainScreen(viewModel: MainViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val dark = isSystemInDarkTheme()

    // Reloj que hace avanzar la ventana de tiempo aunque no lleguen datos.
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            now = System.currentTimeMillis()
        }
    }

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

            if (state.stationIds.size <= 1) CurrentValue(state) else Legend(state, dark)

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

            if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }

            LineChart(
                lines = state.stationIds.map { id ->
                    ChartLine(StationPalette.color(state.colorSlots.getValue(id), dark), state.series[id].orEmpty())
                },
                fromTs = now - state.windowMinutes * 60_000L,
                toTs = now,
                minSpan = MIN_SPAN[state.selected?.key] ?: 1.0,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            )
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

/** Con una sola estación: su último valor en grande. */
@Composable
private fun CurrentValue(state: UiState) {
    val metric = state.selected ?: return
    val last = state.stationIds.firstOrNull()?.let { state.series[it]?.lastOrNull() }
    Text(
        text = formatValue(last?.value, metric.unit),
        style = MaterialTheme.typography.displayMedium,
    )
}

/** Con varias estaciones: una entrada por estación con su color, nombre, último valor y estado. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Legend(state: UiState, dark: Boolean) {
    val unit = state.selected?.unit ?: ""
    FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        state.stationIds.forEach { id ->
            val online = state.online[id] ?: false
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(width = 16.dp, height = 4.dp)
                        .clip(CircleShape)
                        .background(StationPalette.color(state.colorSlots.getValue(id), dark)),
                )
                Spacer(Modifier.width(6.dp))
                Column {
                    Text(id, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        formatValue(state.series[id]?.lastOrNull()?.value, unit),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (!online) {
                        Text("desconectada", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}

private fun formatValue(value: Double?, unit: String): String =
    if (value != null) String.format(Locale.getDefault(), "%.1f %s", value, unit) else "— $unit"

private fun windowLabel(minutes: Int): String =
    if (minutes < 60) "$minutes min" else "${minutes / 60} h"
