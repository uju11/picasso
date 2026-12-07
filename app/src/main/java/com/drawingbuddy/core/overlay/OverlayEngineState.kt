package com.drawingbuddy.core.overlay

import android.graphics.Bitmap
import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.IntSize
import com.drawingbuddy.core.image.GridSettings
import com.drawingbuddy.core.image.ImportedImageMeta
import com.drawingbuddy.core.image.OverlayFilterSettings
import com.drawingbuddy.core.image.RegionSlice
import com.drawingbuddy.core.image.SurfaceSettings

enum class OverlayPanelTab {
    OVERLAY,
    FILTERS,
    GRID,
}

@Immutable
data class OverlayTransform(
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
    val scale: Float = 1f,
    val rotationDegrees: Float = 0f,
    val isFlippedHorizontal: Boolean = false,
)

@Immutable
data class OverlayEngineState(
    val imageMeta: ImportedImageMeta? = null,
    val sourceUriString: String? = null,
    val isImportingImage: Boolean = false,
    val isProcessingFilters: Boolean = false,
    val importError: String? = null,
    val overviewBitmap: Bitmap? = null,
    val detailSlice: RegionSlice? = null,
    val opacity: Float = 0.55f,
    val isOverlayVisible: Boolean = true,
    val isOverlayLocked: Boolean = false,
    val transform: OverlayTransform = OverlayTransform(),
    val filters: OverlayFilterSettings = OverlayFilterSettings(),
    val surface: SurfaceSettings = SurfaceSettings(),
    val grid: GridSettings = GridSettings(),
    val viewportSize: IntSize = IntSize.Zero,
)

fun computeFittedBoxSize(
    contentWidth: Int,
    contentHeight: Int,
    viewport: IntSize,
    fillFraction: Float = 0.9f,
): Size {
    if (contentWidth <= 0 || contentHeight <= 0 || viewport.width <= 0 || viewport.height <= 0) {
        return Size.Zero
    }
    val contentAspect = contentWidth.toFloat() / contentHeight.toFloat()
    val viewAspect = viewport.width.toFloat() / viewport.height.toFloat()
    val maxW = viewport.width * fillFraction
    val maxH = viewport.height * fillFraction
    return if (contentAspect > viewAspect) {
        Size(width = maxW, height = maxW / contentAspect)
    } else {
        Size(width = maxH * contentAspect, height = maxH)
    }
}
