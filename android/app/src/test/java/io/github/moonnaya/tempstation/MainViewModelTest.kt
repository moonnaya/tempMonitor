package io.github.moonnaya.tempstation

import androidx.lifecycle.viewModelScope
import io.github.moonnaya.tempstation.data.Device
import io.github.moonnaya.tempstation.data.LiveEvent
import io.github.moonnaya.tempstation.data.LiveReading
import io.github.moonnaya.tempstation.data.Metric
import io.github.moonnaya.tempstation.data.Point
import io.github.moonnaya.tempstation.data.SensorInfo
import io.github.moonnaya.tempstation.data.SensorKey
import io.github.moonnaya.tempstation.data.StationSource
import io.github.moonnaya.tempstation.ui.MainViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val now = 10_000_000L
    private val temp = Metric("temperature", "Temperatura", "°C")
    private val hum = Metric("humidity", "Humedad", "%")

    // El escenario pedido: dos placas con dos sensores cada una
    private val a0 = SensorKey("esp32-aaaa", "i2c0")
    private val a1 = SensorKey("esp32-aaaa", "i2c1")
    private val b0 = SensorKey("esp32-bbbb", "i2c0")
    private val b1 = SensorKey("esp32-bbbb", "i2c1")

    private inner class FakeSource : StationSource {
        val live = MutableSharedFlow<LiveEvent>()
        /** (medida, desde, hasta) de cada petición de histórico */
        val requests = mutableListOf<Triple<String, Long, Long>>()
        val history = mapOf(
            "temperature" to mapOf(
                // a0 tiene además una lectura de hace 2 h 30 min, para las pruebas de desplazamiento
                a0 to listOf(Point(now - 9_000_000, 19.0), Point(now - 60_000, 20.0)), a1 to listOf(Point(now - 60_000, 21.0)),
                b0 to listOf(Point(now - 60_000, 22.0)), b1 to listOf(Point(now - 60_000, 23.0)),
            ),
            "humidity" to mapOf(a0 to listOf(Point(now - 60_000, 50.0))),
        )
        override suspend fun metrics() = listOf(temp, hum)
        // Desordenado a propósito: los colores se asignan ordenando por placa y sensor
        override suspend fun devices() = listOf(
            // Placa retirada: sin datos en la ventana y desconectada -> no se muestra
            Device("estacion-1", null, false, listOf(SensorInfo("default"))),
            Device("esp32-bbbb", null, false, listOf(SensorInfo("i2c1"), SensorInfo("i2c0"))),
            Device("esp32-aaaa", "salon", true, listOf(SensorInfo("i2c0", "ventana"), SensorInfo("i2c1"))),
        )
        override suspend fun readings(metric: String, fromTs: Long, toTs: Long, maxPoints: Int): Map<SensorKey, List<Point>> {
            requests += Triple(metric, fromTs, toTs)
            return history[metric].orEmpty().mapValues { (_, pts) -> pts.filter { it.ts in fromTs..toTs } }
        }
        override fun liveEvents(): Flow<LiveEvent> = live
    }

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    private fun values(vm: MainViewModel, key: SensorKey) = vm.state.value.series[key].orEmpty().map { it.value }

    @Test
    fun `dos placas con dos sensores, leyenda placa - sensor y colores estables`() = runTest(dispatcher) {
        val source = FakeSource()
        val vm = MainViewModel(source, clock = { now })
        advanceUntilIdle()

        val s = vm.state.value
        val legacy = SensorKey("estacion-1", "default")
        assertEquals(listOf(a0, a1, b0, b1, legacy), s.sensorKeys)
        assertEquals(listOf(a0, a1, b0, b1), s.visibleSensorKeys)
        assertEquals(listOf(20.0, 21.0, 22.0, 23.0), s.visibleSensorKeys.map { values(vm, it).single() })
        assertEquals(
            listOf("salon - ventana", "salon - i2c1", "esp32-bbbb - i2c0", "esp32-bbbb - i2c1"),
            s.visibleSensorKeys.map(s::label),
        )
        assertEquals(mapOf("esp32-aaaa" to true, "esp32-bbbb" to false, "estacion-1" to false), s.online)

        source.live.emit(LiveEvent.Connected)
        source.live.emit(LiveEvent.Reading(LiveReading(a1, now, mapOf("temperature" to 21.5, "humidity" to 55.0), "salon", "exterior")))
        // Un sensor nuevo toma el siguiente color sin cambiar los de los demás
        val c0 = SensorKey("esp32-cccc", "i2c0")
        source.live.emit(LiveEvent.Reading(LiveReading(c0, now, mapOf("temperature" to 18.0))))
        source.live.emit(LiveEvent.Status("esp32-aaaa", false))
        advanceUntilIdle()
        assertTrue(vm.state.value.live)
        assertEquals(listOf(21.0, 21.5), values(vm, a1))
        assertEquals("salon - exterior", vm.state.value.label(a1))  // el alias llega con la lectura
        assertEquals(listOf(18.0), values(vm, c0))
        assertEquals(mapOf(a0 to 0, a1 to 1, b0 to 2, b1 to 3, legacy to 4, c0 to 5), vm.state.value.colorSlots)
        assertEquals(false, vm.state.value.online["esp32-aaaa"])

        // Al cambiar a humedad se mezcla el histórico con lo ya recibido en directo; los colores no cambian
        vm.selectMetric(hum)
        advanceUntilIdle()
        assertEquals(listOf(50.0), values(vm, a0))
        assertEquals(listOf(55.0), values(vm, a1))
        assertEquals(mapOf(a0 to 0, a1 to 1, b0 to 2, b1 to 3, legacy to 4, c0 to 5), vm.state.value.colorSlots)
        // En humedad, b0 y b1 no tienen datos y su placa está desconectada: fuera de la leyenda
        assertEquals(listOf(a0, a1, c0), vm.state.value.visibleSensorKeys)

        vm.selectWindow(60)
        advanceUntilIdle()
        // Ventana de 1 h en directo: se descargan las 3 h anteriores a "ahora"
        assertEquals(Triple("humidity", now - 3 * HOUR, now), source.requests.last())

        vm.viewModelScope.cancel()
    }

    @Test
    fun `desplazarse al pasado descarga ese tramo y volver a ahora retoma el directo`() = runTest(dispatcher) {
        val source = FakeSource()
        val vm = MainViewModel(source, clock = { now })
        vm.selectWindow(60)
        advanceUntilIdle()
        val requestsBefore = source.requests.size

        // Un desplazamiento pequeño cabe en lo ya descargado: no pide nada
        vm.pan(-10 * 60_000L)
        advanceUntilIdle()
        assertEquals(now - 10 * 60_000L, vm.state.value.viewEnd)
        assertEquals(requestsBefore, source.requests.size)

        // Dos horas atrás ya no: pide una ventana a cada lado de la visible (que termina en now - 2h10m)
        vm.pan(-2 * HOUR)
        advanceUntilIdle()
        val end = now - 2 * HOUR - 10 * 60_000L
        assertEquals(end, vm.state.value.viewEnd)
        assertEquals(Triple("temperature", end - 2 * HOUR, end + HOUR), source.requests.last())

        // Del tramo descargado [now - 4h10m, now - 1h10m] solo entra la lectura de hace 2 h 30 min
        assertEquals(listOf(19.0), values(vm, a0))
        // Mientras se mira el pasado, las lecturas en directo no borran lo descargado
        source.live.emit(LiveEvent.Reading(LiveReading(a0, now, mapOf("temperature" to 30.0))))
        advanceUntilIdle()
        assertEquals(listOf(19.0, 30.0), values(vm, a0))

        // No se puede ir al futuro: al pasar de "ahora" vuelve al directo
        vm.pan(10 * HOUR)
        advanceUntilIdle()
        assertTrue(vm.state.value.following)

        vm.pan(-HOUR)
        vm.goLive()
        advanceUntilIdle()
        assertTrue(vm.state.value.following)

        vm.viewModelScope.cancel()
    }

    private companion object {
        const val HOUR = 3_600_000L
    }
}
