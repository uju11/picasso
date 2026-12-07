package com.drawingbuddy.ui.overlay

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.drawingbuddy.core.overlay.OverlayEngineState
import com.drawingbuddy.core.overlay.computeFittedBoxSize
import kotlin.math.roundToInt

@Composable
fun OverlayImageLayer(
    state: OverlayEngineState,
    gesturesEnabled: Boolean,
    onViewportSizeChanged: (IntSize) -> Unit,
    onTransformGesture: (Offset, Offset, Float, Float) -> Unit,
    modifier: Modifier = Modifier,
    containerSizeOverride: IntSize? = null,
    fitFillFraction: Float = 0.9f,
) {
    val meta = state.imageMeta
    val viewport = containerSizeOverride ?: state.viewportSize
    val canManipulate = gesturesEnabled &&
        meta != null &&
        !state.isOverlayLocked &&
        state.isOverlayVisible

    Box(
        modifier = modifier
            .fillMaxSize()
            .then(
                if (containerSizeOverride == null) {
                    Modifier.onSizeChanged(onViewportSizeChanged)
                } else {
                    Modifier
                },
            )
            .pointerInput(canManipulate, viewport) {
                if (!canManipulate) return@pointerInput
                val center = Offset(viewport.width / 2f, viewport.height / 2f)
                detectTransformGestures { centroid, pan, zoom, rotation ->
                    onTransformGesture(
                        centroid - center,
                        pan,
                        zoom,
                        rotation,
                    )
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (meta != null && viewport.width > 0 && viewport.height > 0) {
            val baseSize = computeFittedBoxSize(
                contentWidth = meta.displayWidth,
                contentHeight = meta.displayHeight,
                viewport = viewport,
                fillFraction = fitFillFraction,
            )
            val density = LocalDensity.current
            val baseWidthDp = with(density) { baseSize.width.toDp() }
            val baseHeightDp = with(density) { baseSize.height.toDp() }

            val overviewImage = remember(state.overviewBitmap) {
                state.overviewBitmap?.asImageBitmap()
            }
            val detailSlice = state.detailSlice
            val detailImage = remember(detailSlice?.bitmap) {
                detailSlice?.bitmap?.asImageBitmap()
            }

            val transform = state.transform
            Canvas(
                modifier = Modifier
                    .size(baseWidthDp, baseHeightDp)
                    .graphicsLayer {
                        translationX = transform.offsetX
                        translationY = transform.offsetY
                        scaleX = transform.scale * (if (transform.isFlippedHorizontal) -1f else 1f)
                        scaleY = transform.scale
                        rotationZ = transform.rotationDegrees
                        alpha = if (state.isOverlayVisible) state.opacity else 0f
                    },
            ) {
                overviewImage?.let { img ->
                    drawImage(
                        image = img,
                        dstOffset = IntOffset.Zero,
                        dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
                    )
                }
                if (detailSlice != null && detailImage != null) {
                    val rect = detailSlice.normalizedRect
                    val left = (rect.left * size.width).roundToInt()
                    val top = (rect.top * size.height).roundToInt()
                    val right = (rect.right * size.width).roundToInt()
                    val bottom = (rect.bottom * size.height).roundToInt()
                    drawImage(
                        image = detailImage,
                        dstOffset = IntOffset(left, top),
                        dstSize = IntSize(
                            (right - left).coerceAtLeast(1),
                            (bottom - top).coerceAtLeast(1),
                        ),
                    )
                }
            }
        }
    }
}
