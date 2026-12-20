package io.github.moonnaya.tempstation.data

object Series {
    /** Une puntos de varias fuentes: descarta los anteriores a [fromTs], quita duplicados y ordena por tiempo. */
    fun merge(current: List<Point>, incoming: List<Point>, fromTs: Long): List<Point> {
        val last = current.lastOrNull()
        // Caso habitual en directo: un punto nuevo posterior al último. Se evita reordenar todo.
        if (incoming.size == 1 && last != null && incoming[0].ts > last.ts) {
            val firstKept = current.indexOfFirst { it.ts >= fromTs }.let { if (it < 0) current.size else it }
            return current.subList(firstKept, current.size) + incoming
        }
        return (current + incoming)
            .filter { it.ts >= fromTs }
            .distinctBy { it.ts }
            .sortedBy { it.ts }
    }

    /**
     * Separa la serie en tramos continuos: se corta donde hay un hueco mucho mayor que la separación habitual
     * entre puntos (placa apagada, sin WiFi...), para no dibujar una recta inventada sobre el hueco.
     */
    fun segments(points: List<Point>, minGapMs: Long = 120_000): List<List<Point>> {
        if (points.size < 3) return listOf(points)
        val gaps = points.zipWithNext { a, b -> b.ts - a.ts }
        val typical = gaps.sorted()[gaps.size / 2]
        val maxGap = maxOf(minGapMs, typical * 5)
        val result = mutableListOf(mutableListOf(points[0]))
        for (i in 1 until points.size) {
            if (points[i].ts - points[i - 1].ts > maxGap) result += mutableListOf<Point>()
            result.last() += points[i]
        }
        return result
    }
}
