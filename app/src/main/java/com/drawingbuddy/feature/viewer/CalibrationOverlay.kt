package com.drawingbuddy.feature.viewer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.drawingbuddy.R
import com.drawingbuddy.core.image.NormalizedPoint
import kotlin.math.roundToInt

private val HANDLE_LABELS = listOf("TL", "TR", "BR", "BL")

@Composable
internal fun CalibrationQuadOverlay(
    corners: List<NormalizedPoint>,
    isQuadValid: Boolean,
    onCornerMoved: (Int, Offset) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (corners.size != 4) return

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val widthPx = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
        val heightPx = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)
        val handleSize = 38.dp
        val handleHalfPx = with(density) { (handleSize / 2).toPx() }
        val lineColor = if (isQuadValid) Color(0xFF8AB4F8) else Color(0xFFFF5252)

        Canvas(modifier = Modifier.fillMaxSize()) {
            val pts = corners.map { pt ->
                Offset(pt.x * size.width, pt.y * size.height)
            }

            val maskPath = Path().apply {
                fillType = PathFillType.EvenOdd
                moveTo(0f, 0f)
                lineTo(size.width, 0f)
                lineTo(size.width, size.height)
                lineTo(0f, size.height)
                close()
                moveTo(pts[0].x, pts[0].y)
                lineTo(pts[1].x, pts[1].y)
                lineTo(pts[2].x, pts[2].y)
                lineTo(pts[3].x, pts[3].y)
                close()
            }
            drawPath(path = maskPath, color = Color(0x88000000))

            val quadPath = Path().apply {
                moveTo(pts[0].x, pts[0].y)
                lineTo(pts[1].x, pts[1].y)
                lineTo(pts[2].x, pts[2].y)
                lineTo(pts[3].x, pts[3].y)
                close()
            }
            drawPath(
                path = quadPath,
                color = lineColor,
                style = Stroke(width = 2.5.dp.toPx()),
            )

            // Midpoint perspective guide lines to help square up against physical edges.
            val topMid = Offset((pts[0].x + pts[1].x) / 2f, (pts[0].y + pts[1].y) / 2f)
            val bottomMid = Offset((pts[3].x + pts[2].x) / 2f, (pts[3].y + pts[2].y) / 2f)
            val leftMid = Offset((pts[0].x + pts[3].x) / 2f, (pts[0].y + pts[3].y) / 2f)
            val rightMid = Offset((pts[1].x + pts[2].x) / 2f, (pts[1].y + pts[2].y) / 2f)
            drawLine(
                color = lineColor.copy(alpha = 0.5f),
                start = topMid,
                end = bottomMid,
                strokeWidth = 1.dp.toPx(),
            )
            drawLine(
                color = lineColor.copy(alpha = 0.5f),
                start = leftMid,
                end = rightMid,
                strokeWidth = 1.dp.toPx(),
            )
        }

        corners.forEachIndexed { index, point ->
            val offsetX = (point.x * widthPx - handleHalfPx).roundToInt()
            val offsetY = (point.y * heightPx - handleHalfPx).roundToInt()
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .offset { IntOffset(offsetX, offsetY) }
                    .size(handleSize)
                    .clip(CircleShape)
                    .background(Color(0xCC0E0F12))
                    .border(width = 2.5.dp, color = lineColor, shape = CircleShape)
                    .pointerInput(index, widthPx, heightPx) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            onCornerMoved(
                                index,
                                Offset(dragAmount.x / widthPx, dragAmount.y / heightPx),
                            )
                        }
                    },
            ) {
                Text(
                    text = HANDLE_LABELS[index],
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                )
            }
        }
    }
}

@Composable
internal fun CalibrationControlBar(
    hasFrozenFrame: Boolean,
    isQuadValid: Boolean,
    onApply: () -> Unit,
    onCancel: () -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = Color(0xCC121418),
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Text(
                text = when {
                    !hasFrozenFrame -> stringResource(R.string.calibration_waiting_frame)
                    !isQuadValid -> stringResource(R.string.calibration_invalid_quad)
                    else -> stringResource(R.string.calibration_hint)
                },
                style = MaterialTheme.typography.labelMedium,
                color = if (isQuadValid) {
                    MaterialTheme.colorScheme.onBackground
                } else {
                    MaterialTheme.colorScheme.error
                },
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                TextButton(onClick = onReset) {
                    Text(text = stringResource(R.string.calibration_reset))
                }
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(text = stringResource(R.string.calibration_cancel))
                }
                Button(
                    onClick = onApply,
                    enabled = isQuadValid,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(text = stringResource(R.string.calibration_apply))
                }
            }
        }
    }
}
