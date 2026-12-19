package io.github.moonnaya.tempstation

import io.github.moonnaya.tempstation.data.Point
import io.github.moonnaya.tempstation.data.Series
import io.github.moonnaya.tempstation.ui.decimalsFor
import io.github.moonnaya.tempstation.ui.niceTicks
import io.github.moonnaya.tempstation.ui.yRange
import org.junit.Assert.assertEquals
import org.junit.Test

class SeriesTest {
    private fun p(ts: Long, v: Double = ts.toDouble()) = Point(ts, v)

    @Test
    fun `append de un punto nuevo descarta los que salen de la ventana`() {
        val merged = Series.merge(listOf(p(1), p(5), p(10)), listOf(p(12)), fromTs = 5)
        assertEquals(listOf(p(5), p(10), p(12)), merged)
    }

    @Test
    fun `mezcla historico y directo sin duplicados y ordenado`() {
        val merged = Series.merge(listOf(p(10), p(20), p(30)), listOf(p(30), p(25), p(40)), fromTs = 0)
        assertEquals(listOf(10L, 20L, 25L, 30L, 40L), merged.map { it.ts })
    }

    @Test
    fun `rango Y con margen y rango minimo`() {
        assertEquals(9.0..21.0, yRange(listOf(10.0, 20.0), minSpan = 1.0))
        // 28,63..28,77 con rango mínimo 1 -> 28,2..29,2 más un 10 % de margen
        val r = yRange(listOf(28.63, 28.77), minSpan = 1.0)
        assertEquals(28.1, r.start, 1e-9)
        assertEquals(29.3, r.endInclusive, 1e-9)
    }

    @Test
    fun `marcas del eje Y redondas y con decimales suficientes`() {
        val ticks = niceTicks(28.1..29.3)
        assertEquals(listOf(28.25, 28.5, 28.75, 29.0, 29.25), ticks.map { Math.round(it * 100) / 100.0 })
        assertEquals(2, decimalsFor(ticks))
        assertEquals(0, decimalsFor(niceTicks(1000.0..1020.0)))
        // Ninguna etiqueta repetida (el fallo de la versión anterior)
        val labels = ticks.map { String.format("%.${decimalsFor(ticks)}f", it) }
        assertEquals(labels.size, labels.toSet().size)
    }
}
