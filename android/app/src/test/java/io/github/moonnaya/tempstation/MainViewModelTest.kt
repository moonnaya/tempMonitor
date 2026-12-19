package io.github.moonnaya.tempstation

import androidx.lifecycle.viewModelScope
import io.github.moonnaya.tempstation.data.LiveEvent
import io.github.moonnaya.tempstation.data.LiveReading
import io.github.moonnaya.tempstation.data.Metric
import io.github.moonnaya.tempstation.data.Point
import io.github.moonnaya.tempstation.data.Station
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

    private inner class FakeSource : StationSource {
        val live = MutableSharedFlow<LiveEvent>()
        val requests = mutableListOf<Pair<String, Int>>()
        val history = mapOf(
            "temperature" to mapOf("s1" to listOf(Point(now - 60_000, 20.0)), "s2" to listOf(Point(now - 60_000, 25.0))),
            "humidity" to mapOf("s1" to listOf(Point(now - 60_000, 50.0))),
        )
        override suspend fun metrics() = listOf(temp, hum)
        override suspend fun stations() = listOf(Station("s1", true), Station("s2", false))
        override suspend fun readings(metric: String, minutes: Int): Map<String, List<Point>> {
            requests += metric to minutes
            return history[metric].orEmpty()
        }
        override fun liveEvents(): Flow<LiveEvent> = live
    }

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    private fun values(vm: MainViewModel, id: String) = vm.state.value.series[id].orEmpty().map { it.value }

    @Test
    fun `varias estaciones en directo, estado y colores estables`() = runTest(dispatcher) {
        val source = FakeSource()
        val vm = MainViewModel(source, clock = { now })
        advanceUntilIdle()

        assertEquals(temp, vm.state.value.selected)
        assertEquals(listOf(20.0), values(vm, "s1"))
        assertEquals(listOf(25.0), values(vm, "s2"))
        assertEquals(mapOf("s1" to true, "s2" to false), vm.state.value.online)
        assertEquals(listOf("s1", "s2"), vm.state.value.stationIds)

        source.live.emit(LiveEvent.Connected)
        source.live.emit(LiveEvent.Reading(LiveReading("s1", now, mapOf("temperature" to 21.0, "humidity" to 55.0))))
        // Una estación nueva toma el siguiente color sin cambiar los de las demás
        source.live.emit(LiveEvent.Reading(LiveReading("s0", now, mapOf("temperature" to 18.0))))
        source.live.emit(LiveEvent.Status("s1", false))
        advanceUntilIdle()
        assertTrue(vm.state.value.live)
        assertEquals(listOf(20.0, 21.0), values(vm, "s1"))
        assertEquals(listOf(18.0), values(vm, "s0"))
        assertEquals(mapOf("s1" to 0, "s2" to 1, "s0" to 2), vm.state.value.colorSlots)
        assertEquals(false, vm.state.value.online["s1"])

        // Al cambiar a humedad se mezcla el histórico con lo ya recibido en directo
        vm.selectMetric(hum)
        advanceUntilIdle()
        assertEquals(listOf(50.0, 55.0), values(vm, "s1"))
        assertEquals(mapOf("s1" to 0, "s2" to 1, "s0" to 2), vm.state.value.colorSlots)

        vm.selectWindow(60)
        advanceUntilIdle()
        assertEquals("humidity" to 60, source.requests.last())

        vm.viewModelScope.cancel()
    }
}
