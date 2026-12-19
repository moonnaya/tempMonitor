package io.github.moonnaya.tempstation.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.moonnaya.tempstation.BuildConfig
import io.github.moonnaya.tempstation.data.HttpStationSource
import io.github.moonnaya.tempstation.data.LiveEvent
import io.github.moonnaya.tempstation.data.LiveReading
import io.github.moonnaya.tempstation.data.Metric
import io.github.moonnaya.tempstation.data.Point
import io.github.moonnaya.tempstation.data.Series
import io.github.moonnaya.tempstation.data.StationSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class UiState(
    val metrics: List<Metric> = emptyList(),
    val selected: Metric? = null,
    val windowMinutes: Int = 15,
    /** Puntos de la medida seleccionada, por estación. */
    val series: Map<String, List<Point>> = emptyMap(),
    /** Estado de cada estación conocida: true = en línea. */
    val online: Map<String, Boolean> = emptyMap(),
    /**
     * Posición de color de cada estación, en orden de aparición. No cambia al aparecer otras
     * estaciones ni al cambiar de medida: el color sigue a la estación.
     */
    val colorSlots: Map<String, Int> = emptyMap(),
    val loading: Boolean = false,
    val live: Boolean = false,
    val error: String? = null,
) {
    /** Estaciones en el orden de la leyenda (el de sus colores). */
    val stationIds: List<String> get() = colorSlots.entries.sortedBy { it.value }.map { it.key }
}

class MainViewModel(
    private val source: StationSource = HttpStationSource(BuildConfig.BACKEND_URL, BuildConfig.API_TOKEN),
    private val clock: () -> Long = System::currentTimeMillis,
) : ViewModel() {

    val windowOptions = listOf(5, 15, 30, 60, 180, 720, 1440)

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /**
     * Lecturas recibidas en directo (todas las medidas y estaciones). Se mezclan con el histórico al cambiar
     * de medida o de ventana, para no perder las que lleguen mientras se descarga el histórico.
     */
    private val liveBuffer = ArrayDeque<LiveReading>()
    private var historyJob: Job? = null

    init {
        viewModelScope.launch { loadInitial() }
        viewModelScope.launch { listenLive() }
    }

    fun selectMetric(metric: Metric) {
        if (metric == _state.value.selected) return
        _state.update { it.copy(selected = metric, series = emptyMap()) }
        loadHistory()
    }

    fun selectWindow(minutes: Int) {
        if (minutes == _state.value.windowMinutes) return
        _state.update { it.copy(windowMinutes = minutes) }
        loadHistory()
    }

    private fun fromTs(): Long = clock() - _state.value.windowMinutes * 60_000L

    private suspend fun loadInitial() {
        while (true) {
            try {
                val metrics = source.metrics()
                val stations = source.stations()
                _state.update { s ->
                    s.copy(
                        metrics = metrics,
                        selected = s.selected ?: metrics.firstOrNull(),
                        online = s.online + stations.associate { it.stationId to it.online },
                        colorSlots = withSlots(s.colorSlots, stations.map { it.stationId }),
                        error = null,
                    )
                }
                loadHistory()
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(error = "Sin conexión con ${BuildConfig.BACKEND_URL}: ${e.message}") }
                delay(5_000)
            }
        }
    }

    private fun loadHistory() {
        val metric = _state.value.selected ?: return
        val minutes = _state.value.windowMinutes
        historyJob?.cancel()
        historyJob = viewModelScope.launch {
            _state.update { it.copy(loading = true) }
            try {
                val history = source.readings(metric.key, minutes)
                val live = liveBuffer
                    .mapNotNull { r -> r.values[metric.key]?.let { r.stationId to Point(r.ts, it) } }
                    .groupBy({ it.first }, { it.second })
                val from = fromTs()
                val merged = (history.keys + live.keys).associateWith { id ->
                    Series.merge(history[id].orEmpty(), live[id].orEmpty(), from)
                }
                _state.update {
                    it.copy(
                        series = merged,
                        colorSlots = withSlots(it.colorSlots, merged.keys.sorted()),
                        loading = false,
                        error = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(loading = false, error = "Error cargando datos: ${e.message}") }
            }
        }
    }

    private suspend fun listenLive() {
        while (true) {
            try {
                source.liveEvents().collect { event ->
                    when (event) {
                        LiveEvent.Connected -> _state.update { it.copy(live = true) }
                        is LiveEvent.Reading -> onReading(event.reading)
                        is LiveEvent.Status -> _state.update {
                            it.copy(
                                online = it.online + (event.stationId to event.online),
                                colorSlots = withSlots(it.colorSlots, listOf(event.stationId)),
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Se reintenta abajo.
            }
            _state.update { it.copy(live = false) }
            delay(3_000)
        }
    }

    private fun onReading(reading: LiveReading) {
        liveBuffer.addLast(reading)
        val oldest = clock() - windowOptions.max() * 60_000L
        while (liveBuffer.isNotEmpty() && (liveBuffer.first().ts < oldest || liveBuffer.size > MAX_BUFFER)) {
            liveBuffer.removeFirst()
        }

        val id = reading.stationId
        val metric = _state.value.selected
        val value = metric?.let { reading.values[it.key] }
        _state.update { s ->
            s.copy(
                online = s.online + (id to true),
                colorSlots = withSlots(s.colorSlots, listOf(id)),
                series = if (value == null) s.series
                else s.series + (id to Series.merge(s.series[id].orEmpty(), listOf(Point(reading.ts, value)), fromTs())),
            )
        }
    }

    private companion object {
        const val MAX_BUFFER = 50_000

        /** Asigna la siguiente posición de color a las estaciones nuevas, sin tocar las existentes. */
        fun withSlots(current: Map<String, Int>, ids: List<String>): Map<String, Int> {
            var result = current
            for (id in ids) if (id !in result) result = result + (id to result.size)
            return result
        }
    }
}
