package io.github.moonnaya.tempstation.ui

import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.moonnaya.tempstation.data.Point
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToLong

data class ChartLine(val color: Color, val points: List<Point>)

/**
 * Escala del eje Y: el rango de los datos, ampliado al menos a [minSpan] (para que el ruido del sensor
 * no parezca una montaña) y con un 10 % de margen.
 */
fun yRange(values: List<Double>, minSpan: Double = 1.0): ClosedFloatingPointRange<Double> {
    if (values.isEmpty()) return 0.0..1.0
    var min = values.min()
    var max = values.max()
    if (max - min < minSpan) {
        val mid = (min + max) / 2
        min = mid - minSpan / 2
        max = mid + minSpan / 2
    }
    val pad = (max - min) * 0.1
    return (min - pad)..(max + pad)
}

/**
 * Marcas "redondas" (múltiplos de 1, 2, 2,5 o 5 × 10^n) dentro del rango: el paso más grande que da
 * al menos [minTicks] marcas.
 */
fun niceTicks(range: ClosedFloatingPointRange<Double>, minTicks: Int = 4): List<Double> {
    val span = range.endInclusive - range.start
    if (span <= 0) return listOf(range.start)
    val magnitude = 10.0.pow(floor(log10(span)))
    val steps = listOf(magnitude, magnitude / 10).flatMap { m -> listOf(10.0, 5.0, 2.5, 2.0, 1.0).map { it * m } }
    fun ticksFor(step: Double): List<Double> {
        val first = ceil(range.start / step - 1e-9) * step
        return generateSequence(first) { it + step }.takeWhile { it <= range.endInclusive + 1e-9 }.toList()
    }
    return steps.map(::ticksFor).firstOrNull { it.size >= minTicks } ?: ticksFor(steps.last())
}

/** Decimales mínimos para que las marcas se distingan: 0,25 -> 2; 0,5 -> 1; 5 -> 0. */
fun decimalsFor(ticks: List<Double>): Int {
    if (ticks.size < 2) return 1
    val step = ticks[1] - ticks[0]
    return (0..3).firstOrNull { d -> val x = step * 10.0.pow(d); abs(x - x.roundToLong()) < 1e-6 } ?: 3
}

/**
 * Gráfica de líneas con el tiempo en X (de [fromTs] a [toTs]) y la medida en Y: una línea por estación.
 * Dibujada a mano con Canvas para no depender de librerías de gráficas.
 */
@Composable
fun LineChart(
    lines: List<ChartLine>,
    fromTs: Long,
    toTs: Long,
    minSpan: Double,
    modifier: Modifier = Modifier,
) {
    val measurer = rememberTextMeasurer()
    val surface = MaterialTheme.colorScheme.surface
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    val labelStyle = TextStyle(color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
    val emptyStyle = TextStyle(color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
    val timeFormat = SimpleDateFormat(if (toTs - fromTs <= 10 * 60_000L) "HH:mm:ss" else "HH:mm", Locale.getDefault())

    val visible = lines.map { it.copy(points = it.points.filter { p -> p.ts in fromTs..toTs }) }
    val range = yRange(visible.flatMap { l -> l.points.map { it.value } }, minSpan)
    val ticks = niceTicks(range)
    val decimals = decimalsFor(ticks)

    Canvas(modifier) {
        val yLabels = ticks.map { measurer.measure(String.format(Locale.getDefault(), "%.${decimals}f", it), labelStyle) }
        val left = (yLabels.maxOfOrNull { it.size.width } ?: 0) + 8.dp.toPx()
        val bottomLabelHeight = measurer.measure("00:00", labelStyle).size.height
        val top = bottomLabelHeight / 2f
        val bottom = size.height - bottomLabelHeight - 6.dp.toPx()
        val right = size.width - 6.dp.toPx()
        val width = right - left
        val height = bottom - top

        fun x(ts: Long) = left + width * (ts - fromTs).toFloat() / max(1L, toTs - fromTs).toFloat()
        fun y(v: Double) = bottom - height * ((v - range.start) / (range.endInclusive - range.start)).toFloat()

        // Rejilla horizontal + etiquetas del eje Y
        ticks.forEachIndexed { i, v ->
            val label = yLabels[i]
            drawLine(gridColor, Offset(left, y(v)), Offset(right, y(v)), strokeWidth = 1f)
            drawText(label, topLeft = Offset(left - label.size.width - 6.dp.toPx(), y(v) - label.size.height / 2f))
        }
        // Etiquetas del eje X (tiempo)
        val xTicks = 4
        for (i in 0..xTicks) {
            val ts = fromTs + (toTs - fromTs) * i / xTicks
            val label = measurer.measure(timeFormat.format(Date(ts)), labelStyle)
            val xPos = (x(ts) - label.size.width / 2f).coerceIn(0f, size.width - label.size.width)
            drawLine(gridColor, Offset(x(ts), top), Offset(x(ts), bottom), strokeWidth = 1f)
            drawText(label, topLeft = Offset(xPos, bottom + 4.dp.toPx()))
        }

        if (visible.all { it.points.isEmpty() }) {
            val text = measurer.measure("Sin datos en este intervalo", emptyStyle)
            drawText(text, topLeft = Offset(left + (width - text.size.width) / 2f, top + (height - text.size.height) / 2f))
            return@Canvas
        }

        for (line in visible) {
            if (line.points.isEmpty()) continue
            val path = Path()
            line.points.forEachIndexed { i, p ->
                if (i == 0) path.moveTo(x(p.ts), y(p.value)) else path.lineTo(x(p.ts), y(p.value))
            }
            drawPath(path, line.color, style = Stroke(width = 2.dp.toPx(), join = StrokeJoin.Round))
        }
        // Último valor de cada estación: punto con anillo del color de fondo para que se distinga si se solapan.
        for (line in visible) {
            val last = line.points.lastOrNull() ?: continue
            val c = Offset(x(last.ts), y(last.value))
            drawCircle(surface, radius = 6.dp.toPx(), center = c)
            drawCircle(line.color, radius = 4.dp.toPx(), center = c)
        }
    }
}
