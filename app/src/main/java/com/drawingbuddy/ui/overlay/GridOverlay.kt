package com.drawingbuddy.ui.overlay

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drawingbuddy.core.image.GridMode
import com.drawingbuddy.core.image.GridSettings
import com.drawingbuddy.core.image.SurfaceSettings
import com.drawingbuddy.core.overlay.computeFittedBoxSize
import kotlin.math.min
import kotlin.math.roundToInt

@Composable
fun GridOverlay(
    grid: GridSettings,
    modifier: Modifier = Modifier,
    surface: SurfaceSettings = SurfaceSettings(),
    fitSurfaceAspect: Boolean = true,
) {
    if (grid.mode == GridMode.NONE) return

    val strokePx = with(LocalDensity.current) { grid.thicknessDp.coerceIn(0.5f, 5f).dp.toPx() }
    val lineColor = Color(grid.colorArgb.toInt())
    val textMeasurer = rememberTextMeasurer()

    Canvas(modifier = modifier.fillMaxSize()) {
        if (size.width <= 1f || size.height <= 1f) return@Canvas

        val useSurfaceRect = fitSurfaceAspect &&
            surface.matchSurfaceAspect &&
            surface.isValid
        val boxSize = if (useSurfaceRect) {
            computeFittedBoxSize(
                contentWidth = surface.width.roundToInt().coerceAtLeast(10),
                contentHeight = surface.height.roundToInt().coerceAtLeast(10),
                viewport = IntSize(size.width.roundToInt(), size.height.roundToInt()),
                fillFraction = 1f,
            )
        } else {
            size
        }
        val origin = Offset(
            x = (size.width - boxSize.width) / 2f,
            y = (size.height - boxSize.height) / 2f,
        )

        when (grid.mode) {
            GridMode.NONE -> Unit
            GridMode.THIRDS -> drawUniformGrid(
                origin = origin,
                boxSize = boxSize,
                cols = 3,
                rows = 3,
                color = lineColor,
                strokePx = strokePx,
            )
            GridMode.CUSTOM -> {
                val n = grid.divisions.coerceIn(2, 12)
                drawUniformGrid(
                    origin = origin,
                    boxSize = boxSize,
                    cols = n,
                    rows = n,
                    color = lineColor,
                    strokePx = strokePx,
                )
            }
            GridMode.REAL_UNITS -> drawRealUnitsGrid(
                origin = origin,
                boxSize = boxSize,
                surface = surface,
                cellSize = grid.realCellSize,
                color = lineColor,
                strokePx = strokePx,
                drawOuterBorder = useSurfaceRect || surface.matchSurfaceAspect,
            )
            GridMode.SECTIONS -> drawSectionGrid(
                origin = origin,
                boxSize = boxSize,
                grid = grid,
                color = lineColor,
                strokePx = strokePx,
                textMeasurer = textMeasurer,
            )
        }
    }
}

private fun DrawScope.drawUniformGrid(
    origin: Offset,
    boxSize: Size,
    cols: Int,
    rows: Int,
    color: Color,
    strokePx: Float,
) {
    for (c in 1 until cols) {
        val x = origin.x + boxSize.width * c / cols.toFloat()
        drawLine(
            color = color,
            start = Offset(x, origin.y),
            end = Offset(x, origin.y + boxSize.height),
            strokeWidth = strokePx,
        )
    }
    for (r in 1 until rows) {
        val y = origin.y + boxSize.height * r / rows.toFloat()
        drawLine(
            color = color,
            start = Offset(origin.x, y),
            end = Offset(origin.x + boxSize.width, y),
            strokeWidth = strokePx,
        )
    }
}

private fun DrawScope.drawRealUnitsGrid(
    origin: Offset,
    boxSize: Size,
    surface: SurfaceSettings,
    cellSize: Float,
    color: Color,
    strokePx: Float,
    drawOuterBorder: Boolean,
) {
    if (!surface.isValid || cellSize <= 0f) {
        drawUniformGrid(origin, boxSize, cols = 4, rows = 4, color = color, strokePx = strokePx)
        return
    }
    val safeCell = cellSize.coerceAtLeast(0.1f)
    val maxLines = 80
    val stepX = if (surface.width / safeCell > maxLines) surface.width / maxLines else safeCell
    val stepY = if (surface.height / safeCell > maxLines) surface.height / maxLines else safeCell

    var posX = stepX
    while (posX < surface.width - stepX * 0.01f) {
        val x = origin.x + (posX / surface.width) * boxSize.width
        drawLine(
            color = color,
            start = Offset(x, origin.y),
            end = Offset(x, origin.y + boxSize.height),
            strokeWidth = strokePx,
        )
        posX += stepX
    }

    var posY = stepY
    while (posY < surface.height - stepY * 0.01f) {
        val y = origin.y + (posY / surface.height) * boxSize.height
        drawLine(
            color = color,
            start = Offset(origin.x, y),
            end = Offset(origin.x + boxSize.width, y),
            strokeWidth = strokePx,
        )
        posY += stepY
    }

    if (drawOuterBorder) {
        drawRect(
            color = color,
            topLeft = origin,
            size = boxSize,
            style = Stroke(width = strokePx),
        )
    }
}

private fun DrawScope.drawSectionGrid(
    origin: Offset,
    boxSize: Size,
    grid: GridSettings,
    color: Color,
    strokePx: Float,
    textMeasurer: TextMeasurer,
) {
    val rows = grid.sectionRows.coerceIn(1, 12)
    val cols = grid.sectionCols.coerceIn(1, 12)
    val activeRow = grid.activeSectionRow.coerceIn(0, rows - 1)
    val activeCol = grid.activeSectionCol.coerceIn(0, cols - 1)

    val tileW = boxSize.width / cols.toFloat()
    val tileH = boxSize.height / rows.toFloat()
    val dimColor = Color(0x6E000000)
    val doneFill = Color(0x3D69F0AE)
    val doneAccent = Color(0xFF69F0AE)
    val activeAccent = Color(0xFF8AB4F8)

    for (r in 0 until rows) {
        for (c in 0 until cols) {
            val left = origin.x + c * tileW
            val top = origin.y + r * tileH
            val isActive = r == activeRow && c == activeCol
            val isDone = grid.isTileCompleted(r, c)

            if (!isActive) {
                drawRect(
                    color = dimColor,
                    topLeft = Offset(left, top),
                    size = Size(tileW, tileH),
                )
            }
            if (isDone) {
                drawRect(
                    color = doneFill,
                    topLeft = Offset(left, top),
                    size = Size(tileW, tileH),
                )
                val checkSize = min(tileW, tileH) * 0.28f
                val cx = left + tileW / 2f
                val cy = top + tileH / 2f
                val checkPath = Path().apply {
                    moveTo(cx - checkSize * 0.45f, cy + checkSize * 0.02f)
                    lineTo(cx - checkSize * 0.1f, cy + checkSize * 0.38f)
                    lineTo(cx + checkSize * 0.5f, cy - checkSize * 0.34f)
                }
                drawPath(
                    path = checkPath,
                    color = doneAccent,
                    style = Stroke(
                        width = (strokePx * 1.8f).coerceIn(2.5f, 7f),
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    ),
                )
            }
        }
    }

    drawUniformGrid(
        origin = origin,
        boxSize = boxSize,
        cols = cols,
        rows = rows,
        color = color,
        strokePx = strokePx,
    )
    drawRect(
        color = color,
        topLeft = origin,
        size = boxSize,
        style = Stroke(width = strokePx),
    )

    val activeTopLeft = Offset(
        x = origin.x + activeCol * tileW,
        y = origin.y + activeRow * tileH,
    )
    val activeSize = Size(tileW, tileH)
    drawRect(
        color = activeAccent,
        topLeft = activeTopLeft,
        size = activeSize,
        style = Stroke(width = (strokePx * 2.2f).coerceIn(3f, 8f)),
    )

    val labelText = "R${activeRow + 1}·C${activeCol + 1}"
    val measured = textMeasurer.measure(
        text = labelText,
        style = TextStyle(
            color = Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
        ),
    )
    val padX = 6.dp.toPx()
    val padY = 3.dp.toPx()
    val badgeW = measured.size.width + padX * 2f
    val badgeH = measured.size.height + padY * 2f
    if (tileW >= badgeW + 6f && tileH >= badgeH + 6f) {
        val badgeOffset = Offset(activeTopLeft.x + 5f, activeTopLeft.y + 5f)
        drawRect(
            color = Color(0xCC0E0F12),
            topLeft = badgeOffset,
            size = Size(badgeW, badgeH),
        )
        drawText(
            textLayoutResult = measured,
            topLeft = Offset(badgeOffset.x + padX, badgeOffset.y + padY),
        )
    }
}
