package io.github.moonnaya.tempstation.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.moonnaya.tempstation.BuildConfig
import io.github.moonnaya.tempstation.data.HttpStationSource
import io.github.moonnaya.tempstation.data.LiveEvent
import io.github.moonnaya.tempstation.data.LiveReading
import io.github.moonnaya.tempstation.data.Metric
import io.github.moonnaya.tempstation.data.Point
import io.github.moonnaya.tempstation.data.SensorKey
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
    /**
     * Fin de la ventana visible (ms epoch) cuando el usuario se ha desplazado al pasado; null = en directo
     * (la ventana termina en "ahora" y avanza con él).
     */
    val viewEnd: Long? = null,
    /** Puntos de la medida seleccionada, por sensor de cada placa (de un rango algo mayor que el visible). */
    val series: Map<SensorKey, List<Point>> = emptyMap(),
    /** Estado de cada placa: true = en línea. */
    val online: Map<String, Boolean> = emptyMap(),
    /** Alias opcionales de placas y sensores (null = sin alias, se muestra el ID). */
    val deviceNames: Map<String, String?> = emptyMap(),
    val sensorNames: Map<SensorKey, String?> = emptyMap(),
    /**
     * Posición de color de cada sensor, en orden de aparición. No cambia al aparecer otros sensores
     * ni al cambiar de medida: el color sigue al sensor.
     */
    val colorSlots: Map<SensorKey, Int> = emptyMap(),
    val loading: Boolean = false,
    val live: Boolean = false,
    val error: String? = null,
) {
    /** Todos los sensores conocidos, en el orden de sus colores. */
    val sensorKeys: List<SensorKey> get() = colorSlots.entries.sortedBy { it.value }.map { it.key }

    /**
     * Los que se muestran en la leyenda y la gráfica: con datos en la ventana elegida o con la placa en línea.
     * Así un sensor retirado desaparece solo, y vuelve con su mismo color si reaparece.
     */
    val visibleSensorKeys: List<SensorKey>
        get() = sensorKeys.filter { !series[it].isNullOrEmpty() || online[it.deviceId] == true }

    /** Texto de la leyenda: "placa - sensor", con el alias si lo hay y el ID si no. */
    val following: Boolean get() = viewEnd == null

    fun label(key: SensorKey): String =
        "${deviceNames[key.deviceId] ?: key.deviceId} - ${sensorNames[key] ?: key.sensorId}"
}

class MainViewModel(
    private val source: StationSource = HttpStationSource(BuildConfig.BACKEND_URL, BuildConfig.API_TOKEN),
    private val clock: () -> Long = System::currentTimeMillis,
) : ViewModel() {

    val windowOptions = listOf(5, 15, 30, 60, 180, 720, 1440)

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /**
     * Lecturas recibidas en directo (todas las medidas y sensores). Se mezclan con el histórico al cambiar
     * de medida o de ventana, para no perder las que lleguen mientras se descarga el histórico.
     */
    private val liveBuffer = ArrayDeque<LiveReading>()
    private var historyJob: Job? = null

    /** Rango ya descargado para la medida y ventana actuales (null = hay que descargar). */
    private var loaded: LongRange? = null

    init {
        viewModelScope.launch { loadInitial() }
        viewModelScope.launch { listenLive() }
    }

    fun selectMetric(metric: Metric) {
        if (metric == _state.value.selected) return
        _state.update { it.copy(selected = metric, series = emptyMap()) }
        loaded = null
        ensureLoaded(immediate = true)
    }

    fun selectWindow(minutes: Int) {
        if (minutes == _state.value.windowMinutes) return
        _state.update { it.copy(windowMinutes = minutes) }
        loaded = null
        ensureLoaded(immediate = true)
    }

    /**
     * Desplaza la ventana [deltaMs] (negativo = hacia el pasado). Si se llega a "ahora", vuelve al modo
     * en directo; no se puede ir al futuro.
     */
    fun pan(deltaMs: Long) {
        val now = clock()
        val end = (_state.value.viewEnd ?: now) + deltaMs
        _state.update { it.copy(viewEnd = if (end >= now - FOLLOW_SNAP_MS) null else end) }
        ensureLoaded(immediate = false)
    }

    fun goLive() {
        if (_state.value.following) return
        _state.update { it.copy(viewEnd = null) }
        ensureLoaded(immediate = true)
    }

    private fun windowMs(): Long = _state.value.windowMinutes * 60_000L

    /**
     * Descarga, si hace falta, un rango de tres ventanas alrededor de la visible (una a cada lado) para poder
     * desplazarse sin esperas. Mientras se arrastra se espera a que el gesto se calme ([immediate] = false).
     */
    private fun ensureLoaded(immediate: Boolean) {
        val w = windowMs()
        val now = clock()
        val end = _state.value.viewEnd ?: now
        val visibleFrom = end - w
        val current = loaded
        // En directo el borde derecho lo cubren las lecturas del WebSocket; si no, hace falta margen a ambos lados.
        val covered = current != null && visibleFrom - w / 2 >= current.first &&
            (_state.value.following || end + w / 2 <= current.last || current.last >= now)
        if (covered) return

        // Tres ventanas: la visible y una a cada lado; si a la derecha no cabe (llega a "ahora"), dos a la izquierda.
        val to = minOf(now, end + w)
        val from = minOf(to - 3 * w, visibleFrom - w)
        loadHistory(from, to, delayMs = if (immediate) 0 else PAN_DEBOUNCE_MS)
    }

    private suspend fun loadInitial() {
        while (true) {
            try {
                val metrics = source.metrics()
                val devices = source.devices().sortedBy { it.deviceId }
                val sensors = devices.flatMap { d -> d.sensors.sortedBy { it.sensorId }.map { d to it } }
                _state.update { s ->
                    s.copy(
                        metrics = metrics,
                        selected = s.selected ?: metrics.firstOrNull(),
                        online = s.online + devices.associate { it.deviceId to it.online },
                        deviceNames = s.deviceNames + devices.associate { it.deviceId to it.name },
                        sensorNames = s.sensorNames +
                            sensors.associate { (d, sensor) -> SensorKey(d.deviceId, sensor.sensorId) to sensor.name },
                        colorSlots = withSlots(s.colorSlots, sensors.map { (d, sensor) -> SensorKey(d.deviceId, sensor.sensorId) }),
                        error = null,
                    )
                }
                ensureLoaded(immediate = true)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(error = "Sin conexión con ${BuildConfig.BACKEND_URL}: ${e.message}") }
                delay(5_000)
            }
        }
    }

    private fun loadHistory(from: Long, to: Long, delayMs: Long) {
        val metric = _state.value.selected ?: return
        historyJob?.cancel()
        historyJob = viewModelScope.launch {
            delay(delayMs)
            _state.update { it.copy(loading = true) }
            try {
                val history = source.readings(metric.key, from, to, MAX_POINTS)
                val live = liveBuffer
                    .filter { it.ts >= from }
                    .mapNotNull { r -> r.values[metric.key]?.let { r.key to Point(r.ts, it) } }
                    .groupBy({ it.first }, { it.second })
                val merged = (history.keys + live.keys).associateWith { key ->
                    Series.merge(history[key].orEmpty(), live[key].orEmpty(), from)
                }
                loaded = from..to
                _state.update {
                    it.copy(
                        series = merged,
                        colorSlots = withSlots(it.colorSlots, merged.keys.sortedWith(KEY_ORDER)),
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
                        is LiveEvent.Status -> _state.update { it.copy(online = it.online + (event.deviceId to event.online)) }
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

        val key = reading.key
        val value = _state.value.selected?.let { reading.values[it.key] }
        // En directo se descarta lo que queda más de dos ventanas atrás, para que la memoria no crezca sin fin;
        // desplazado al pasado no se descarta nada (son los datos que se están mirando).
        val keepFrom = if (_state.value.following) {
            val from = clock() - 3 * windowMs()
            loaded?.let { if (it.first < from) loaded = from..maxOf(it.last, from) }
            from
        } else {
            Long.MIN_VALUE
        }
        _state.update { s ->
            s.copy(
                online = s.online + (key.deviceId to true),
                // Cada lectura trae los alias actuales del firmware: sin alias, se vuelve a mostrar el ID.
                deviceNames = s.deviceNames + (key.deviceId to reading.deviceName),
                sensorNames = s.sensorNames + (key to reading.sensorName),
                colorSlots = withSlots(s.colorSlots, listOf(key)),
                series = if (value == null) s.series
                else s.series + (key to Series.merge(s.series[key].orEmpty(), listOf(Point(reading.ts, value)), keepFrom)),
            )
        }
    }

    private companion object {
        const val MAX_BUFFER = 100_000
        /** Puntos por serie en cada descarga (tres ventanas): ~200 por ventana visible, de sobra para la pantalla. */
        const val MAX_POINTS = 600
        const val PAN_DEBOUNCE_MS = 250L
        /** A menos de esto de "ahora", el desplazamiento vuelve al modo en directo. */
        const val FOLLOW_SNAP_MS = 2_000L
        val KEY_ORDER = compareBy<SensorKey>({ it.deviceId }, { it.sensorId })

        /** Asigna la siguiente posición de color a los sensores nuevos, sin tocar los existentes. */
        fun withSlots(current: Map<SensorKey, Int>, keys: List<SensorKey>): Map<SensorKey, Int> {
            var result = current
            for (key in keys) if (key !in result) result = result + (key to result.size)
            return result
        }
    }
}
