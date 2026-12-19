package io.github.moonnaya.tempstation.ui

import androidx.compose.ui.graphics.Color

/**
 * Paleta categórica validada (también para daltonismo) en orden fijo: la estación N usa siempre el color N.
 * El modo oscuro usa los mismos tonos ajustados para fondo oscuro, no otra paleta.
 * Hay 8 colores; a partir de la novena estación se usa un gris neutro (no se inventan colores).
 */
object StationPalette {
    private val light = listOf(0xFF257DE0, 0xFFF47230, 0xFF00B894, 0xFFF2A600, 0xFFEE7FAC, 0xFF008A17, 0xFF6A4CE2, 0xFFEC4647)
    private val dark = listOf(0xFF338CED, 0xFFE76624, 0xFF00A888, 0xFFD28E05, 0xFFE24D8B, 0xFF0AAC23, 0xFF9887EF, 0xFFEB6263)
    private const val OVERFLOW = 0xFF8A8A8A

    fun color(slot: Int, darkTheme: Boolean): Color =
        Color((if (darkTheme) dark else light).getOrElse(slot) { OVERFLOW })
}
