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
}
