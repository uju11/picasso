package com.drawingbuddy.core.overlay

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import com.drawingbuddy.core.data.AppPreferencesRepository
import com.drawingbuddy.core.data.LoadedDrawingSession
import com.drawingbuddy.core.image.GridMode
import com.drawingbuddy.core.image.GridSettings
import com.drawingbuddy.core.image.ImportedImageMeta
import com.drawingbuddy.core.image.NormalizedRect
import com.drawingbuddy.core.image.OverlayFilterSettings
import com.drawingbuddy.core.image.OverlayImageProcessor
import com.drawingbuddy.core.image.RegionBitmapLoader
import com.drawingbuddy.core.image.RegionSlice
import com.drawingbuddy.core.image.SurfaceSettings
import com.drawingbuddy.core.image.SurfaceUnit
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Shared overlay, filter, grid, and BitmapRegionDecoder controller used by both Solo and Viewer.
 */
class OverlayController @Inject constructor(
    private val regionBitmapLoader: RegionBitmapLoader,
    private val overlayImageProcessor: OverlayImageProcessor,
    private val preferencesRepository: AppPreferencesRepository,
) {
    private val _state = MutableStateFlow(OverlayEngineState())
    val state: StateFlow<OverlayEngineState> = _state.asStateFlow()

    private var scope: CoroutineScope? = null
    private var isInteractionBlocked: () -> Boolean = { false }

    private var rawOverviewBitmap: Bitmap? = null
    private var rawDetailSlice: RegionSlice? = null

    private var importJob: Job? = null
    private var detailJob: Job? = null
    private var filterJob: Job? = null
    private var hasUserEditedSettings = false

    fun attach(
        coroutineScope: CoroutineScope,
        interactionBlocked: () -> Boolean = { false },
    ) {
        scope = coroutineScope
        isInteractionBlocked = interactionBlocked
        coroutineScope.launch {
            val saved = preferencesRepository.readInitialSettings()
            if (!hasUserEditedSettings) {
                _state.update { current ->
                    current.copy(
                        opacity = saved.overlayOpacity,
                        filters = saved.filters,
                        surface = saved.surface,
                        grid = saved.grid,
                    )
                }
                if (rawOverviewBitmap != null && !saved.filters.isIdentity) {
                    scheduleFilterRefresh(0L)
                }
            }
        }
    }

    fun onViewportSizeChanged(size: IntSize) {
        if (size.width <= 0 || size.height <= 0) return
        if (_state.value.viewportSize == size) return
        _state.update { it.copy(viewportSize = size) }
        scheduleDetailRefresh()
    }

    fun onImageSelected(uri: Uri, onImported: () -> Unit = {}) {
        val activeScope = scope ?: return
        importJob?.cancel()
        detailJob?.cancel()
        filterJob?.cancel()
        importJob = activeScope.launch {
            _state.update { it.copy(isImportingImage = true, importError = null) }
            try {
                val meta = regionBitmapLoader.importFromUri(uri)
                val targetPx = max(
                    _state.value.viewportSize.width,
                    _state.value.viewportSize.height,
                ).coerceIn(1024, 1800)
                val overview = regionBitmapLoader.decodeRegion(
                    meta = meta,
                    normalizedCrop = NormalizedRect.FULL,
                    targetMaxPx = targetPx,
                ) ?: error("Unable to decode image")

                rawOverviewBitmap = overview
                rawDetailSlice = null

                val displayOverview = overlayImageProcessor.applyFilters(overview, _state.value.filters)
                _state.update {
                    it.copy(
                        imageMeta = meta,
                        sourceUriString = uri.toString(),
                        isImportingImage = false,
                        isProcessingFilters = false,
                        importError = null,
                        overviewBitmap = displayOverview,
                        detailSlice = null,
                        isOverlayVisible = true,
                        isOverlayLocked = false,
                        transform = OverlayTransform(),
                    )
                }
                onImported()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        isImportingImage = false,
                        isProcessingFilters = false,
                        importError = e.localizedMessage ?: "Failed to import image",
                    )
                }
            }
        }
    }

    suspend fun restoreFromSession(session: LoadedDrawingSession) {
        importJob?.cancel()
        detailJob?.cancel()
        filterJob?.cancel()
        hasUserEditedSettings = true

        _state.update { current ->
            current.copy(
                opacity = session.opacity,
                isOverlayVisible = session.isOverlayVisible,
                isOverlayLocked = session.isOverlayLocked,
                transform = session.transform,
                filters = session.filters,
                surface = session.surface,
                grid = session.grid,
                sourceUriString = session.referenceImageUri,
            )
        }

        val localPath = session.referenceLocalPath
        val uriString = session.referenceImageUri
        val meta = when {
            !localPath.isNullOrBlank() -> regionBitmapLoader.importFromLocalPath(localPath)
            !uriString.isNullOrBlank() -> runCatching {
                regionBitmapLoader.importFromUri(Uri.parse(uriString))
            }.getOrNull()
            else -> null
        }

        if (meta != null) {
            val targetPx = max(
                _state.value.viewportSize.width,
                _state.value.viewportSize.height,
            ).coerceIn(1024, 1800)
            val overview = regionBitmapLoader.decodeRegion(
                meta = meta,
                normalizedCrop = NormalizedRect.FULL,
                targetMaxPx = targetPx,
            )
            if (overview != null) {
                rawOverviewBitmap = overview
                rawDetailSlice = null
                val displayOverview = overlayImageProcessor.applyFilters(overview, session.filters)
                _state.update { current ->
                    current.copy(
                        imageMeta = meta,
                        sourceUriString = uriString ?: current.sourceUriString,
                        overviewBitmap = displayOverview,
                        detailSlice = null,
                        isImportingImage = false,
                        isProcessingFilters = false,
                        importError = null,
                    )
                }
                scheduleDetailRefresh()
            }
        }
        persistSettings()
    }

    fun dismissImportError() {
        _state.update { it.copy(importError = null) }
    }

    fun onOpacityChanged(value: Float) {
        hasUserEditedSettings = true
        _state.update { state ->
            if (isInteractionBlocked()) return@update state
            state.copy(opacity = value.coerceIn(0f, 1f))
        }
        persistSettings()
    }

    fun onToggleVisibility() {
        _state.update { state ->
            if (isInteractionBlocked()) return@update state
            state.copy(isOverlayVisible = !state.isOverlayVisible)
        }
    }

    fun onToggleLock() {
        _state.update { state ->
            if (isInteractionBlocked()) return@update state
            state.copy(isOverlayLocked = !state.isOverlayLocked)
        }
    }

    fun onToggleFlip() {
        _state.update { state ->
            if (isInteractionBlocked() || state.isOverlayLocked || state.imageMeta == null) return@update state
            state.copy(
                transform = state.transform.copy(
                    isFlippedHorizontal = !state.transform.isFlippedHorizontal,
                ),
            )
        }
        scheduleDetailRefresh()
    }

    fun onResetTransform() {
        detailJob?.cancel()
        _state.update { state ->
            if (isInteractionBlocked() || state.isOverlayLocked || state.imageMeta == null) return@update state
            rawDetailSlice = null
            state.copy(
                transform = OverlayTransform(),
                detailSlice = null,
            )
        }
    }

    fun onTransformGesture(
        centroidOffsetFromCenter: Offset,
        pan: Offset,
        zoomChange: Float,
        rotationChangeDegrees: Float,
    ) {
        _state.update { state ->
            if (isInteractionBlocked() || state.isOverlayLocked || !state.isOverlayVisible || state.imageMeta == null) {
                return@update state
            }
            val current = state.transform
            val newScale = (current.scale * zoomChange).coerceIn(MIN_SCALE, MAX_SCALE)
            val appliedZoom = if (current.scale > 0f) newScale / current.scale else 1f

            val rad = Math.toRadians(rotationChangeDegrees.toDouble())
            val cosTheta = cos(rad).toFloat()
            val sinTheta = sin(rad).toFloat()

            val dx = current.offsetX - centroidOffsetFromCenter.x
            val dy = current.offsetY - centroidOffsetFromCenter.y
            val rotatedX = (dx * cosTheta - dy * sinTheta) * appliedZoom
            val rotatedY = (dx * sinTheta + dy * cosTheta) * appliedZoom

            val maxPan = max(state.viewportSize.width, state.viewportSize.height).coerceAtLeast(1080) * newScale
            val newOffsetX = (centroidOffsetFromCenter.x + rotatedX + pan.x).coerceIn(-maxPan, maxPan)
            val newOffsetY = (centroidOffsetFromCenter.y + rotatedY + pan.y).coerceIn(-maxPan, maxPan)
            val newRotation = (current.rotationDegrees + rotationChangeDegrees) % 360f

            state.copy(
                transform = current.copy(
                    offsetX = newOffsetX,
                    offsetY = newOffsetY,
                    scale = newScale,
                    rotationDegrees = newRotation,
                ),
            )
        }
        scheduleDetailRefresh()
    }

    fun onBrightnessChanged(value: Float) {
        updateFilters(debounceMs = FILTER_SLIDER_DEBOUNCE_MS) {
            it.copy(brightness = value.coerceIn(-1f, 1f))
        }
    }

    fun onContrastChanged(value: Float) {
        updateFilters(debounceMs = FILTER_SLIDER_DEBOUNCE_MS) {
            it.copy(contrast = value.coerceIn(0.2f, 2.5f))
        }
    }

    fun onSaturationChanged(value: Float) {
        updateFilters(debounceMs = FILTER_SLIDER_DEBOUNCE_MS) {
            it.copy(saturation = value.coerceIn(0f, 2f))
        }
    }

    fun onToggleGrayscale() {
        updateFilters(debounceMs = 0L) {
            it.copy(isGrayscale = !it.isGrayscale)
        }
    }

    fun onToggleInvert() {
        updateFilters(debounceMs = 0L) {
            it.copy(isInverted = !it.isInverted)
        }
    }

    fun onToggleLineArt() {
        updateFilters(debounceMs = 0L) {
            it.copy(isLineArt = !it.isLineArt)
        }
    }

    fun onLineArtThresholdChanged(value: Float) {
        updateFilters(debounceMs = FILTER_SLIDER_DEBOUNCE_MS) {
            it.copy(lineArtThreshold = value.coerceIn(15f, 240f))
        }
    }

    fun onTogglePosterize() {
        updateFilters(debounceMs = 0L) {
            it.copy(posterizeLevels = if (it.posterizeLevels == null) 4 else null)
        }
    }

    fun onPosterizeLevelsChanged(levels: Int) {
        updateFilters(debounceMs = FILTER_SLIDER_DEBOUNCE_MS) {
            it.copy(posterizeLevels = levels.coerceIn(3, 8))
        }
    }

    fun onResetFilters() {
        updateFilters(debounceMs = 0L) {
            OverlayFilterSettings()
        }
    }

    fun onGridModeChanged(mode: GridMode) {
        updateGridAndSurface { state ->
            state.copy(grid = state.grid.copy(mode = mode))
        }
    }

    fun onGridDivisionsChanged(divisions: Int) {
        updateGridAndSurface { state ->
            state.copy(grid = state.grid.copy(divisions = divisions.coerceIn(2, 12)))
        }
    }

    fun onGridColorChanged(colorArgb: Long) {
        updateGridAndSurface { state ->
            state.copy(grid = state.grid.copy(colorArgb = colorArgb))
        }
    }

    fun onGridThicknessChanged(thicknessDp: Float) {
        updateGridAndSurface { state ->
            state.copy(grid = state.grid.copy(thicknessDp = thicknessDp.coerceIn(0.5f, 5f)))
        }
    }

    fun onRealCellSizeChanged(cellSize: Float) {
        if (!cellSize.isFinite()) return
        updateGridAndSurface { state ->
            state.copy(grid = state.grid.copy(realCellSize = cellSize.coerceIn(0.2f, 500f)))
        }
    }

    fun onSurfaceWidthChanged(width: Float) {
        if (!width.isFinite()) return
        updateGridAndSurface { state ->
            state.copy(
                surface = state.surface.copy(
                    width = width.coerceIn(0.5f, 10000f),
                    matchSurfaceAspect = true,
                ),
            )
        }
    }

    fun onSurfaceHeightChanged(height: Float) {
        if (!height.isFinite()) return
        updateGridAndSurface { state ->
            state.copy(
                surface = state.surface.copy(
                    height = height.coerceIn(0.5f, 10000f),
                    matchSurfaceAspect = true,
                ),
            )
        }
    }

    fun onSurfaceUnitChanged(unit: SurfaceUnit) {
        updateGridAndSurface { state ->
            state.copy(surface = state.surface.copy(unit = unit))
        }
    }

    fun onToggleMatchSurfaceAspect() {
        updateGridAndSurface { state ->
            state.copy(
                surface = state.surface.copy(
                    matchSurfaceAspect = !state.surface.matchSurfaceAspect,
                ),
            )
        }
    }

    fun onSectionRowsChanged(rows: Int) {
        updateGridAndSurface { state ->
            val clampedRows = rows.coerceIn(1, 12)
            state.copy(
                grid = state.grid.copy(
                    sectionRows = clampedRows,
                    activeSectionRow = state.grid.activeSectionRow.coerceIn(0, clampedRows - 1),
                ),
            )
        }
    }

    fun onSectionColsChanged(cols: Int) {
        updateGridAndSurface { state ->
            val clampedCols = cols.coerceIn(1, 12)
            state.copy(
                grid = state.grid.copy(
                    sectionCols = clampedCols,
                    activeSectionCol = state.grid.activeSectionCol.coerceIn(0, clampedCols - 1),
                ),
            )
        }
    }

    fun onSelectSectionTile(row: Int, col: Int) {
        updateGridAndSurface { state ->
            val rows = state.grid.sectionRows.coerceIn(1, 12)
            val cols = state.grid.sectionCols.coerceIn(1, 12)
            state.copy(
                grid = state.grid.copy(
                    activeSectionRow = row.coerceIn(0, rows - 1),
                    activeSectionCol = col.coerceIn(0, cols - 1),
                ),
            )
        }
    }

    fun onStepSectionTile(delta: Int) {
        updateGridAndSurface { state ->
            val rows = state.grid.sectionRows.coerceIn(1, 12)
            val cols = state.grid.sectionCols.coerceIn(1, 12)
            val total = rows * cols
            val currentIdx = state.grid.activeSectionRow.coerceIn(0, rows - 1) * cols +
                state.grid.activeSectionCol.coerceIn(0, cols - 1)
            val nextIdx = ((currentIdx + delta) % total + total) % total
            state.copy(
                grid = state.grid.copy(
                    activeSectionRow = nextIdx / cols,
                    activeSectionCol = nextIdx % cols,
                ),
            )
        }
    }

    fun onToggleActiveSectionDone() {
        updateGridAndSurface { state ->
            val rows = state.grid.sectionRows.coerceIn(1, 12)
            val cols = state.grid.sectionCols.coerceIn(1, 12)
            val row = state.grid.activeSectionRow.coerceIn(0, rows - 1)
            val col = state.grid.activeSectionCol.coerceIn(0, cols - 1)
            val key = GridSettings.tileKey(row, col)
            val updated = state.grid.completedSections.toMutableSet()
            if (!updated.add(key)) {
                updated.remove(key)
            }
            state.copy(grid = state.grid.copy(completedSections = updated))
        }
    }

    fun onClearCompletedSections() {
        updateGridAndSurface { state ->
            state.copy(grid = state.grid.copy(completedSections = emptySet()))
        }
    }

    private inline fun updateGridAndSurface(
        transform: (OverlayEngineState) -> OverlayEngineState,
    ) {
        var changed = false
        _state.update { state ->
            if (isInteractionBlocked()) return@update state
            val next = transform(state)
            if (next == state) return@update state
            hasUserEditedSettings = true
            changed = true
            next
        }
        if (changed) {
            persistSettings()
        }
    }

    private fun persistSettings() {
        val current = _state.value
        preferencesRepository.saveOverlayAndGridSettings(
            surface = current.surface,
            grid = current.grid,
            opacity = current.opacity,
            filters = current.filters,
        )
    }

    private inline fun updateFilters(
        debounceMs: Long,
        transform: (OverlayFilterSettings) -> OverlayFilterSettings,
    ) {
        var changed = false
        _state.update { state ->
            if (isInteractionBlocked()) return@update state
            val next = transform(state.filters)
            if (next == state.filters) return@update state
            hasUserEditedSettings = true
            changed = true
            state.copy(filters = next)
        }
        if (changed) {
            persistSettings()
            scheduleFilterRefresh(debounceMs)
        }
    }

    private fun scheduleFilterRefresh(debounceMs: Long) {
        val activeScope = scope ?: return
        filterJob?.cancel()
        val overviewSrc = rawOverviewBitmap ?: return
        val detailSrc = rawDetailSlice
        val metaPath = _state.value.imageMeta?.filePath
        val targetSettings = _state.value.filters

        if (targetSettings.isIdentity) {
            _state.update {
                it.copy(
                    overviewBitmap = overviewSrc,
                    detailSlice = detailSrc,
                    isProcessingFilters = false,
                )
            }
            return
        }

        filterJob = activeScope.launch {
            _state.update { it.copy(isProcessingFilters = true) }
            if (debounceMs > 0L) {
                delay(debounceMs)
            }
            val latestSettings = _state.value.filters
            val latestOverviewSrc = rawOverviewBitmap ?: return@launch
            val latestDetailSrc = rawDetailSlice

            val filteredOverview = overlayImageProcessor.applyFilters(
                source = latestOverviewSrc,
                settings = latestSettings,
            )
            val filteredDetail = latestDetailSrc?.let { slice ->
                val bmp = overlayImageProcessor.applyFilters(
                    source = slice.bitmap,
                    settings = latestSettings,
                )
                RegionSlice(bmp, slice.normalizedRect)
            }

            _state.update { current ->
                if (current.imageMeta?.filePath == metaPath) {
                    current.copy(
                        overviewBitmap = filteredOverview,
                        detailSlice = filteredDetail,
                        isProcessingFilters = false,
                    )
                } else {
                    current
                }
            }
        }
    }

    private fun scheduleDetailRefresh() {
        val activeScope = scope ?: return
        detailJob?.cancel()
        val state = _state.value
        if (state.imageMeta == null) return
        if (state.viewportSize.width <= 0 || state.viewportSize.height <= 0) return

        if (state.transform.scale <= DETAIL_SCALE_THRESHOLD) {
            rawDetailSlice = null
            if (state.detailSlice != null) {
                _state.update { it.copy(detailSlice = null) }
            }
            return
        }

        detailJob = activeScope.launch {
            delay(DETAIL_DEBOUNCE_MS)
            val latest = _state.value
            val latestMeta = latest.imageMeta ?: return@launch
            if (latest.transform.scale <= DETAIL_SCALE_THRESHOLD) {
                rawDetailSlice = null
                _state.update { it.copy(detailSlice = null) }
                return@launch
            }
            val visibleNorm = computeVisibleNormalizedRect(
                meta = latestMeta,
                viewport = latest.viewportSize,
                transform = latest.transform,
            ) ?: return@launch

            if (visibleNorm.width >= 0.9f && visibleNorm.height >= 0.9f) {
                rawDetailSlice = null
                _state.update { it.copy(detailSlice = null) }
                return@launch
            }

            val targetPx = max(latest.viewportSize.width, latest.viewportSize.height)
                .coerceIn(1024, 1920)
            val rawSliceBitmap = regionBitmapLoader.decodeRegion(
                meta = latestMeta,
                normalizedCrop = visibleNorm,
                targetMaxPx = targetPx,
            ) ?: return@launch

            val rawSlice = RegionSlice(rawSliceBitmap, visibleNorm)
            rawDetailSlice = rawSlice

            val processedSliceBitmap = overlayImageProcessor.applyFilters(
                source = rawSliceBitmap,
                settings = _state.value.filters,
            )

            _state.update { current ->
                if (current.imageMeta?.filePath == latestMeta.filePath) {
                    current.copy(detailSlice = RegionSlice(processedSliceBitmap, visibleNorm))
                } else {
                    current
                }
            }
        }
    }

    private fun computeVisibleNormalizedRect(
        meta: ImportedImageMeta,
        viewport: IntSize,
        transform: OverlayTransform,
    ): NormalizedRect? {
        val baseSize = computeFittedBoxSize(
            contentWidth = meta.displayWidth,
            contentHeight = meta.displayHeight,
            viewport = viewport,
        )
        if (baseSize.width <= 0f || baseSize.height <= 0f || transform.scale <= 0f) return null

        val halfVw = viewport.width / 2f
        val halfVh = viewport.height / 2f
        val rad = Math.toRadians(-transform.rotationDegrees.toDouble())
        val cosInv = cos(rad).toFloat()
        val sinInv = sin(rad).toFloat()
        val flipSign = if (transform.isFlippedHorizontal) -1f else 1f

        val corners = arrayOf(
            Offset(0f, 0f),
            Offset(viewport.width.toFloat(), 0f),
            Offset(0f, viewport.height.toFloat()),
            Offset(viewport.width.toFloat(), viewport.height.toFloat()),
        )

        var minU = Float.POSITIVE_INFINITY
        var minV = Float.POSITIVE_INFINITY
        var maxU = Float.NEGATIVE_INFINITY
        var maxV = Float.NEGATIVE_INFINITY

        for (corner in corners) {
            val sx = corner.x - halfVw - transform.offsetX
            val sy = corner.y - halfVh - transform.offsetY
            val rx = sx * cosInv - sy * sinInv
            val ry = sx * sinInv + sy * cosInv
            val localX = (rx / transform.scale) * flipSign
            val localY = ry / transform.scale
            val u = (localX + baseSize.width / 2f) / baseSize.width
            val v = (localY + baseSize.height / 2f) / baseSize.height
            minU = min(minU, u)
            minV = min(minV, v)
            maxU = max(maxU, u)
            maxV = max(maxV, v)
        }

        val padU = (maxU - minU) * 0.08f
        val padV = (maxV - minV) * 0.08f
        val left = (minU - padU).coerceIn(0f, 1f)
        val top = (minV - padV).coerceIn(0f, 1f)
        val right = (maxU + padU).coerceIn(0f, 1f)
        val bottom = (maxV + padV).coerceIn(0f, 1f)

        if (right - left <= 0.02f || bottom - top <= 0.02f) return null
        return NormalizedRect(left = left, top = top, right = right, bottom = bottom)
    }

    fun release() {
        importJob?.cancel()
        detailJob?.cancel()
        filterJob?.cancel()
        rawOverviewBitmap = null
        rawDetailSlice = null
        scope = null
    }

    companion object {
        private const val MIN_SCALE = 0.15f
        private const val MAX_SCALE = 12f
        private const val DETAIL_SCALE_THRESHOLD = 1.35f
        private const val DETAIL_DEBOUNCE_MS = 180L
        private const val FILTER_SLIDER_DEBOUNCE_MS = 35L
    }
}
