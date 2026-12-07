package com.drawingbuddy.core.image

import androidx.compose.runtime.Immutable
import java.util.Locale

@Immutable
data class OverlayFilterSettings(
    val brightness: Float = 0f,
    val contrast: Float = 1f,
    val saturation: Float = 1f,
    val isGrayscale: Boolean = false,
    val isInverted: Boolean = false,
    val isLineArt: Boolean = false,
    val lineArtThreshold: Float = 80f,
    val posterizeLevels: Int? = null,
) {
    val isIdentity: Boolean
        get() = brightness == 0f &&
            contrast == 1f &&
            saturation == 1f &&
            !isGrayscale &&
            !isInverted &&
            !isLineArt &&
            posterizeLevels == null
}

enum class GridMode {
    NONE,
    THIRDS,
    CUSTOM,
    REAL_UNITS,
    SECTIONS,
}

enum class SurfaceUnit(
    val symbol: String,
    val toCm: Float,
    val stepSize: Float,
) {
    MM("mm", 0.1f, 5f),
    CM("cm", 1f, 1f),
    IN("in", 2.54f, 0.5f),
    FT("ft", 30.48f, 0.25f),
}

@Immutable
data class SurfaceSettings(
    val width: Float = 30f,
    val height: Float = 20f,
    val unit: SurfaceUnit = SurfaceUnit.CM,
    val matchSurfaceAspect: Boolean = false,
) {
    val isValid: Boolean
        get() = width > 0f && height > 0f && width.isFinite() && height.isFinite()

    val aspectRatio: Float
        get() = if (isValid) (width / height).coerceIn(0.2f, 5f) else 1f
}

@Immutable
data class GridSettings(
    val mode: GridMode = GridMode.NONE,
    val divisions: Int = 4,
    val realCellSize: Float = 5f,
    val sectionRows: Int = 3,
    val sectionCols: Int = 3,
    val activeSectionRow: Int = 0,
    val activeSectionCol: Int = 0,
    val completedSections: Set<String> = emptySet(),
    val colorArgb: Long = 0xCCFFFFFF,
    val thicknessDp: Float = 1.5f,
) {
    fun isTileCompleted(row: Int, col: Int): Boolean =
        completedSections.contains(tileKey(row, col))

    fun completedCount(): Int {
        val rows = sectionRows.coerceIn(1, 12)
        val cols = sectionCols.coerceIn(1, 12)
        var count = 0
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                if (isTileCompleted(r, c)) count++
            }
        }
        return count
    }

    fun formatRealCellSummary(surface: SurfaceSettings): String? {
        if (!surface.isValid || mode == GridMode.NONE) return null
        return when (mode) {
            GridMode.NONE -> null
            GridMode.THIRDS -> String.format(
                Locale.US,
                "Cell %.1f × %.1f %s",
                surface.width / 3f,
                surface.height / 3f,
                surface.unit.symbol,
            )
            GridMode.CUSTOM -> {
                val n = divisions.coerceIn(2, 12)
                String.format(
                    Locale.US,
                    "Cell %.1f × %.1f %s",
                    surface.width / n,
                    surface.height / n,
                    surface.unit.symbol,
                )
            }
            GridMode.REAL_UNITS -> {
                val cell = realCellSize.coerceAtLeast(0.1f)
                String.format(
                    Locale.US,
                    "%.1f × %.1f cells (%.1f %s)",
                    surface.width / cell,
                    surface.height / cell,
                    cell,
                    surface.unit.symbol,
                )
            }
            GridMode.SECTIONS -> {
                val rows = sectionRows.coerceIn(1, 12)
                val cols = sectionCols.coerceIn(1, 12)
                val cw = surface.width / cols
                val ch = surface.height / rows
                val row = activeSectionRow.coerceIn(0, rows - 1)
                val col = activeSectionCol.coerceIn(0, cols - 1)
                String.format(
                    Locale.US,
                    "R%d·C%d • %d/%d done • %.1f × %.1f %s",
                    row + 1,
                    col + 1,
                    completedCount(),
                    rows * cols,
                    cw,
                    ch,
                    surface.unit.symbol,
                )
            }
        }
    }

    companion object {
        fun tileKey(row: Int, col: Int): String = "$row:$col"
    }
}
