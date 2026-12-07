package com.drawingbuddy.core.data

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.runtime.Immutable
import com.drawingbuddy.core.data.db.DrawingSessionDao
import com.drawingbuddy.core.data.db.DrawingSessionEntity
import com.drawingbuddy.core.image.GridMode
import com.drawingbuddy.core.image.GridSettings
import com.drawingbuddy.core.image.HomographySolver
import com.drawingbuddy.core.image.NormalizedPoint
import com.drawingbuddy.core.image.OverlayFilterSettings
import com.drawingbuddy.core.image.SurfaceSettings
import com.drawingbuddy.core.image.SurfaceUnit
import com.drawingbuddy.core.overlay.OverlayEngineState
import com.drawingbuddy.core.overlay.OverlayTransform
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

enum class DrawingSessionMode {
    SOLO,
    VIEWER,
}

@Immutable
data class DrawingSessionSummary(
    val id: Long,
    val name: String,
    val mode: DrawingSessionMode,
    val hasReferenceImage: Boolean,
    val isCalibrated: Boolean,
    val gridSummary: String,
    val thumbnailPath: String?,
    val updatedAtMs: Long,
)

@Immutable
data class LoadedDrawingSession(
    val id: Long,
    val name: String,
    val mode: DrawingSessionMode,
    val referenceImageUri: String?,
    val referenceLocalPath: String?,
    val calibration: CalibrationPreferences,
    val surface: SurfaceSettings,
    val grid: GridSettings,
    val opacity: Float,
    val isOverlayVisible: Boolean,
    val isOverlayLocked: Boolean,
    val transform: OverlayTransform,
    val filters: OverlayFilterSettings,
    val thumbnailPath: String?,
    val updatedAtMs: Long,
)

@Singleton
class SessionRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val dao: DrawingSessionDao,
) {
    private val json = Json { ignoreUnknownKeys = true }

    private val assetsDir: File
        get() = File(context.filesDir, ASSETS_DIR).apply { mkdirs() }

    private val thumbsDir: File
        get() = File(context.filesDir, THUMBS_DIR).apply { mkdirs() }

    val sessionsFlow: Flow<List<DrawingSessionSummary>> = dao.observeSessions().map { entities ->
        entities.map { entity ->
            val mode = if (entity.mode == DrawingSessionMode.VIEWER.name) {
                DrawingSessionMode.VIEWER
            } else {
                DrawingSessionMode.SOLO
            }
            val cal = decodeCalibration(entity.calibrationJson)
            val grid = decodeGrid(entity.gridJson)
            val surface = decodeSurface(entity.surfaceJson)
            val gridLabel = grid.formatRealCellSummary(surface) ?: when (grid.mode) {
                GridMode.NONE -> "No grid"
                GridMode.THIRDS -> "Thirds grid"
                GridMode.CUSTOM -> "${grid.divisions}x${grid.divisions} grid"
                GridMode.REAL_UNITS -> "${grid.realCellSize} ${surface.unit.symbol}"
                GridMode.SECTIONS -> "${grid.sectionRows}x${grid.sectionCols} sections"
            }
            DrawingSessionSummary(
                id = entity.id,
                name = entity.name.ifBlank { "Untitled session" },
                mode = mode,
                hasReferenceImage = !entity.referenceLocalPath.isNullOrBlank() ||
                    !entity.referenceImageUri.isNullOrBlank(),
                isCalibrated = cal.isCalibrated,
                gridSummary = gridLabel,
                thumbnailPath = entity.thumbnailPath?.takeIf { File(it).exists() },
                updatedAtMs = entity.updatedAtMs,
            )
        }
    }

    suspend fun saveSession(
        existingSessionId: Long?,
        name: String,
        mode: DrawingSessionMode,
        overlay: OverlayEngineState,
        calibration: CalibrationPreferences,
        thumbnailSource: Bitmap?,
    ): Long = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val existing = existingSessionId?.takeIf { it > 0L }?.let { dao.getById(it) }

        val calJson = json.encodeToString(
            StoredSessionCalibration(
                isCalibrated = calibration.isCalibrated,
                corners = calibration.corners.map { StoredPoint(it.x, it.y) },
            ),
        )
        val surfaceJson = json.encodeToString(
            StoredSessionSurface(
                width = overlay.surface.width,
                height = overlay.surface.height,
                unit = overlay.surface.unit.name,
                matchSurfaceAspect = overlay.surface.matchSurfaceAspect,
            ),
        )
        val gridJson = json.encodeToString(
            StoredSessionGrid(
                mode = overlay.grid.mode.name,
                divisions = overlay.grid.divisions,
                realCellSize = overlay.grid.realCellSize,
                sectionRows = overlay.grid.sectionRows,
                sectionCols = overlay.grid.sectionCols,
                activeSectionRow = overlay.grid.activeSectionRow,
                activeSectionCol = overlay.grid.activeSectionCol,
                completedSections = overlay.grid.completedSections.toList(),
                colorArgb = overlay.grid.colorArgb,
                thicknessDp = overlay.grid.thicknessDp,
            ),
        )
        val overlayJson = json.encodeToString(
            StoredSessionOverlay(
                opacity = overlay.opacity,
                isOverlayVisible = overlay.isOverlayVisible,
                isOverlayLocked = overlay.isOverlayLocked,
                offsetX = overlay.transform.offsetX,
                offsetY = overlay.transform.offsetY,
                scale = overlay.transform.scale,
                rotationDegrees = overlay.transform.rotationDegrees,
                isFlippedHorizontal = overlay.transform.isFlippedHorizontal,
                brightness = overlay.filters.brightness,
                contrast = overlay.filters.contrast,
                saturation = overlay.filters.saturation,
                isGrayscale = overlay.filters.isGrayscale,
                isInverted = overlay.filters.isInverted,
                isLineArt = overlay.filters.isLineArt,
                lineArtThreshold = overlay.filters.lineArtThreshold,
                posterizeLevels = overlay.filters.posterizeLevels,
            ),
        )

        val draft = DrawingSessionEntity(
            id = existing?.id ?: 0L,
            name = name.trim().ifEmpty { "Session ${existing?.id ?: ""}".trim() },
            mode = mode.name,
            referenceImageUri = overlay.sourceUriString ?: existing?.referenceImageUri,
            referenceLocalPath = existing?.referenceLocalPath,
            calibrationJson = calJson,
            surfaceJson = surfaceJson,
            gridJson = gridJson,
            overlayJson = overlayJson,
            thumbnailPath = existing?.thumbnailPath,
            createdAtMs = existing?.createdAtMs ?: now,
            updatedAtMs = now,
        )
        val savedId = dao.upsert(draft)

        var durableRefPath = existing?.referenceLocalPath?.takeIf { File(it).exists() }
        val metaPath = overlay.imageMeta?.filePath
        if (!metaPath.isNullOrBlank()) {
            val srcFile = File(metaPath)
            if (srcFile.exists()) {
                val destAsset = File(assetsDir, "ref_$savedId.img")
                if (srcFile.absolutePath != destAsset.absolutePath) {
                    runCatching { srcFile.copyTo(destAsset, overwrite = true) }
                }
                if (destAsset.exists()) {
                    durableRefPath = destAsset.absolutePath
                }
            }
        } else {
            durableRefPath = null
        }

        val thumbBitmap = thumbnailSource ?: overlay.overviewBitmap
        var durableThumbPath = existing?.thumbnailPath?.takeIf { File(it).exists() }
        if (thumbBitmap != null) {
            val thumbFile = File(thumbsDir, "thumb_$savedId.jpg")
            writeThumbnailJpeg(thumbBitmap, thumbFile)
            if (thumbFile.exists()) {
                durableThumbPath = thumbFile.absolutePath
            }
        }

        if (durableRefPath != draft.referenceLocalPath || durableThumbPath != draft.thumbnailPath) {
            dao.upsert(
                draft.copy(
                    id = savedId,
                    referenceLocalPath = durableRefPath,
                    thumbnailPath = durableThumbPath,
                ),
            )
        }
        savedId
    }

    suspend fun loadSession(sessionId: Long): LoadedDrawingSession? = withContext(Dispatchers.IO) {
        val entity = dao.getById(sessionId) ?: return@withContext null
        val overlayDto = decodeOverlay(entity.overlayJson)
        val mode = if (entity.mode == DrawingSessionMode.VIEWER.name) {
            DrawingSessionMode.VIEWER
        } else {
            DrawingSessionMode.SOLO
        }
        LoadedDrawingSession(
            id = entity.id,
            name = entity.name,
            mode = mode,
            referenceImageUri = entity.referenceImageUri,
            referenceLocalPath = entity.referenceLocalPath?.takeIf { File(it).exists() },
            calibration = decodeCalibration(entity.calibrationJson),
            surface = decodeSurface(entity.surfaceJson),
            grid = decodeGrid(entity.gridJson),
            opacity = overlayDto.opacity.coerceIn(0f, 1f),
            isOverlayVisible = overlayDto.isOverlayVisible,
            isOverlayLocked = overlayDto.isOverlayLocked,
            transform = OverlayTransform(
                offsetX = overlayDto.offsetX,
                offsetY = overlayDto.offsetY,
                scale = overlayDto.scale.coerceIn(0.15f, 12f),
                rotationDegrees = overlayDto.rotationDegrees,
                isFlippedHorizontal = overlayDto.isFlippedHorizontal,
            ),
            filters = OverlayFilterSettings(
                brightness = overlayDto.brightness.coerceIn(-1f, 1f),
                contrast = overlayDto.contrast.coerceIn(0.2f, 2.5f),
                saturation = overlayDto.saturation.coerceIn(0f, 2f),
                isGrayscale = overlayDto.isGrayscale,
                isInverted = overlayDto.isInverted,
                isLineArt = overlayDto.isLineArt,
                lineArtThreshold = overlayDto.lineArtThreshold.coerceIn(15f, 240f),
                posterizeLevels = overlayDto.posterizeLevels?.coerceIn(3, 8),
            ),
            thumbnailPath = entity.thumbnailPath?.takeIf { File(it).exists() },
            updatedAtMs = entity.updatedAtMs,
        )
    }

    suspend fun deleteSession(sessionId: Long) = withContext(Dispatchers.IO) {
        val existing = dao.getById(sessionId)
        dao.deleteById(sessionId)
        existing?.referenceLocalPath?.let { path -> runCatching { File(path).delete() } }
        existing?.thumbnailPath?.let { path -> runCatching { File(path).delete() } }
        runCatching { File(assetsDir, "ref_$sessionId.img").delete() }
        runCatching { File(thumbsDir, "thumb_$sessionId.jpg").delete() }
    }

    private fun writeThumbnailJpeg(source: Bitmap, outFile: File) {
        val longest = max(source.width, source.height).coerceAtLeast(1)
        val scaled = if (longest > THUMB_MAX_PX) {
            val factor = THUMB_MAX_PX.toFloat() / longest.toFloat()
            val w = (source.width * factor).roundToInt().coerceAtLeast(1)
            val h = (source.height * factor).roundToInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(source, w, h, true)
        } else {
            source
        }
        try {
            outFile.outputStream().use { stream ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 84, stream)
            }
        } finally {
            if (scaled !== source) {
                scaled.recycle()
            }
        }
    }

    private fun decodeCalibration(raw: String): CalibrationPreferences = runCatching {
        val dto = json.decodeFromString<StoredSessionCalibration>(raw)
        val pts = dto.corners.takeIf { it.size == 4 }?.map {
            NormalizedPoint(it.x.coerceIn(0f, 1f), it.y.coerceIn(0f, 1f))
        } ?: HomographySolver.DEFAULT_CORNERS
        CalibrationPreferences(isCalibrated = dto.isCalibrated, corners = pts)
    }.getOrDefault(CalibrationPreferences())

    private fun decodeSurface(raw: String): SurfaceSettings = runCatching {
        val dto = json.decodeFromString<StoredSessionSurface>(raw)
        val unit = SurfaceUnit.entries.firstOrNull { it.name == dto.unit } ?: SurfaceUnit.CM
        SurfaceSettings(
            width = if (dto.width > 0f && dto.width.isFinite()) dto.width else 30f,
            height = if (dto.height > 0f && dto.height.isFinite()) dto.height else 20f,
            unit = unit,
            matchSurfaceAspect = dto.matchSurfaceAspect,
        )
    }.getOrDefault(SurfaceSettings())

    private fun decodeGrid(raw: String): GridSettings = runCatching {
        val dto = json.decodeFromString<StoredSessionGrid>(raw)
        val mode = GridMode.entries.firstOrNull { it.name == dto.mode } ?: GridMode.NONE
        val rows = dto.sectionRows.coerceIn(1, 12)
        val cols = dto.sectionCols.coerceIn(1, 12)
        GridSettings(
            mode = mode,
            divisions = dto.divisions.coerceIn(2, 12),
            realCellSize = dto.realCellSize.coerceIn(0.2f, 500f),
            sectionRows = rows,
            sectionCols = cols,
            activeSectionRow = dto.activeSectionRow.coerceIn(0, rows - 1),
            activeSectionCol = dto.activeSectionCol.coerceIn(0, cols - 1),
            completedSections = dto.completedSections.toSet(),
            colorArgb = dto.colorArgb,
            thicknessDp = dto.thicknessDp.coerceIn(0.5f, 5f),
        )
    }.getOrDefault(GridSettings())

    private fun decodeOverlay(raw: String): StoredSessionOverlay = runCatching {
        json.decodeFromString<StoredSessionOverlay>(raw)
    }.getOrDefault(StoredSessionOverlay())

    @Serializable
    private data class StoredPoint(val x: Float, val y: Float)

    @Serializable
    private data class StoredSessionCalibration(
        val isCalibrated: Boolean = false,
        val corners: List<StoredPoint> = emptyList(),
    )

    @Serializable
    private data class StoredSessionSurface(
        val width: Float = 30f,
        val height: Float = 20f,
        val unit: String = SurfaceUnit.CM.name,
        val matchSurfaceAspect: Boolean = false,
    )

    @Serializable
    private data class StoredSessionGrid(
        val mode: String = GridMode.NONE.name,
        val divisions: Int = 4,
        val realCellSize: Float = 5f,
        val sectionRows: Int = 3,
        val sectionCols: Int = 3,
        val activeSectionRow: Int = 0,
        val activeSectionCol: Int = 0,
        val completedSections: List<String> = emptyList(),
        val colorArgb: Long = 0xCCFFFFFF,
        val thicknessDp: Float = 1.5f,
    )

    @Serializable
    private data class StoredSessionOverlay(
        val opacity: Float = 0.55f,
        val isOverlayVisible: Boolean = true,
        val isOverlayLocked: Boolean = false,
        val offsetX: Float = 0f,
        val offsetY: Float = 0f,
        val scale: Float = 1f,
        val rotationDegrees: Float = 0f,
        val isFlippedHorizontal: Boolean = false,
        val brightness: Float = 0f,
        val contrast: Float = 1f,
        val saturation: Float = 1f,
        val isGrayscale: Boolean = false,
        val isInverted: Boolean = false,
        val isLineArt: Boolean = false,
        val lineArtThreshold: Float = 80f,
        val posterizeLevels: Int? = null,
    )

    companion object {
        private const val ASSETS_DIR = "session_assets"
        private const val THUMBS_DIR = "session_thumbs"
        private const val THUMB_MAX_PX = 360
    }
}
