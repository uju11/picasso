package com.drawingbuddy.core.data

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.drawingbuddy.core.image.GridMode
import com.drawingbuddy.core.image.GridSettings
import com.drawingbuddy.core.image.HomographySolver
import com.drawingbuddy.core.image.NormalizedPoint
import com.drawingbuddy.core.image.OverlayFilterSettings
import com.drawingbuddy.core.image.SurfaceSettings
import com.drawingbuddy.core.image.SurfaceUnit
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.drawingBuddyDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "drawing_buddy_prefs",
)

@Immutable
data class CalibrationPreferences(
    val isCalibrated: Boolean = false,
    val corners: List<NormalizedPoint> = HomographySolver.DEFAULT_CORNERS,
)

@Immutable
data class PersistedAppSettings(
    val calibration: CalibrationPreferences = CalibrationPreferences(),
    val surface: SurfaceSettings = SurfaceSettings(),
    val grid: GridSettings = GridSettings(),
    val overlayOpacity: Float = 0.55f,
    val filters: OverlayFilterSettings = OverlayFilterSettings(),
)

/**
 * Persists Viewer calibration, surface dimensions, grid/section progress, and overlay/filter
 * preferences locally using Jetpack Preferences DataStore.
 */
@Singleton
class AppPreferencesRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val writeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var overlaySaveJob: Job? = null

    val settingsFlow: Flow<PersistedAppSettings> = context.drawingBuddyDataStore.data
        .catch { err ->
            if (err is IOException) emit(emptyPreferences()) else throw err
        }
        .map { prefs ->
            val calibration = prefs[KEY_CALIBRATION]?.let(::decodeCalibration) ?: CalibrationPreferences()
            val surface = prefs[KEY_SURFACE]?.let(::decodeSurface) ?: SurfaceSettings()
            val grid = prefs[KEY_GRID]?.let(::decodeGrid) ?: GridSettings()
            val overlay = prefs[KEY_OVERLAY]?.let(::decodeOverlay) ?: StoredOverlayPrefs()

            PersistedAppSettings(
                calibration = calibration,
                surface = surface,
                grid = grid,
                overlayOpacity = overlay.opacity.coerceIn(0f, 1f),
                filters = overlay.filters.toDomain(),
            )
        }

    suspend fun readInitialSettings(): PersistedAppSettings = settingsFlow.first()

    fun saveCalibration(
        isCalibrated: Boolean,
        corners: List<NormalizedPoint>,
    ) {
        val safeCorners = if (corners.size == 4) corners else HomographySolver.DEFAULT_CORNERS
        val dto = StoredCalibration(
            isCalibrated = isCalibrated,
            corners = safeCorners.map { StoredPoint(it.x, it.y) },
        )
        writeScope.launch {
            runCatching {
                context.drawingBuddyDataStore.edit { prefs ->
                    prefs[KEY_CALIBRATION] = json.encodeToString(dto)
                }
            }
        }
    }

    fun saveOverlayAndGridSettings(
        surface: SurfaceSettings,
        grid: GridSettings,
        opacity: Float,
        filters: OverlayFilterSettings,
    ) {
        overlaySaveJob?.cancel()
        overlaySaveJob = writeScope.launch {
            delay(WRITE_DEBOUNCE_MS)
            val surfaceDto = StoredSurface(
                width = surface.width,
                height = surface.height,
                unit = surface.unit.name,
                matchSurfaceAspect = surface.matchSurfaceAspect,
            )
            val gridDto = StoredGrid(
                mode = grid.mode.name,
                divisions = grid.divisions,
                realCellSize = grid.realCellSize,
                sectionRows = grid.sectionRows,
                sectionCols = grid.sectionCols,
                activeSectionRow = grid.activeSectionRow,
                activeSectionCol = grid.activeSectionCol,
                completedSections = grid.completedSections.toList(),
                colorArgb = grid.colorArgb,
                thicknessDp = grid.thicknessDp,
            )
            val overlayDto = StoredOverlayPrefs(
                opacity = opacity.coerceIn(0f, 1f),
                filters = StoredFilters.fromDomain(filters),
            )

            runCatching {
                context.drawingBuddyDataStore.edit { prefs ->
                    prefs[KEY_SURFACE] = json.encodeToString(surfaceDto)
                    prefs[KEY_GRID] = json.encodeToString(gridDto)
                    prefs[KEY_OVERLAY] = json.encodeToString(overlayDto)
                }
            }
        }
    }

    private fun decodeCalibration(raw: String): CalibrationPreferences? = runCatching {
        val dto = json.decodeFromString<StoredCalibration>(raw)
        val corners = dto.corners.takeIf { it.size == 4 }?.map { pt ->
            NormalizedPoint(pt.x.coerceIn(0f, 1f), pt.y.coerceIn(0f, 1f))
        } ?: HomographySolver.DEFAULT_CORNERS
        CalibrationPreferences(
            isCalibrated = dto.isCalibrated,
            corners = corners,
        )
    }.getOrNull()

    private fun decodeSurface(raw: String): SurfaceSettings? = runCatching {
        val dto = json.decodeFromString<StoredSurface>(raw)
        val unit = SurfaceUnit.entries.firstOrNull { it.name == dto.unit } ?: SurfaceUnit.CM
        SurfaceSettings(
            width = if (dto.width > 0f && dto.width.isFinite()) dto.width else 30f,
            height = if (dto.height > 0f && dto.height.isFinite()) dto.height else 20f,
            unit = unit,
            matchSurfaceAspect = dto.matchSurfaceAspect,
        )
    }.getOrNull()

    private fun decodeGrid(raw: String): GridSettings? = runCatching {
        val dto = json.decodeFromString<StoredGrid>(raw)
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
    }.getOrNull()

    private fun decodeOverlay(raw: String): StoredOverlayPrefs? = runCatching {
        json.decodeFromString<StoredOverlayPrefs>(raw)
    }.getOrNull()

    @Serializable
    private data class StoredPoint(val x: Float, val y: Float)

    @Serializable
    private data class StoredCalibration(
        val isCalibrated: Boolean = false,
        val corners: List<StoredPoint> = emptyList(),
    )

    @Serializable
    private data class StoredSurface(
        val width: Float = 30f,
        val height: Float = 20f,
        val unit: String = SurfaceUnit.CM.name,
        val matchSurfaceAspect: Boolean = false,
    )

    @Serializable
    private data class StoredGrid(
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
    private data class StoredFilters(
        val brightness: Float = 0f,
        val contrast: Float = 1f,
        val saturation: Float = 1f,
        val isGrayscale: Boolean = false,
        val isInverted: Boolean = false,
        val isLineArt: Boolean = false,
        val lineArtThreshold: Float = 80f,
        val posterizeLevels: Int? = null,
    ) {
        fun toDomain(): OverlayFilterSettings = OverlayFilterSettings(
            brightness = brightness.coerceIn(-1f, 1f),
            contrast = contrast.coerceIn(0.2f, 2.5f),
            saturation = saturation.coerceIn(0f, 2f),
            isGrayscale = isGrayscale,
            isInverted = isInverted,
            isLineArt = isLineArt,
            lineArtThreshold = lineArtThreshold.coerceIn(15f, 240f),
            posterizeLevels = posterizeLevels?.coerceIn(3, 8),
        )

        companion object {
            fun fromDomain(settings: OverlayFilterSettings): StoredFilters = StoredFilters(
                brightness = settings.brightness,
                contrast = settings.contrast,
                saturation = settings.saturation,
                isGrayscale = settings.isGrayscale,
                isInverted = settings.isInverted,
                isLineArt = settings.isLineArt,
                lineArtThreshold = settings.lineArtThreshold,
                posterizeLevels = settings.posterizeLevels,
            )
        }
    }

    @Serializable
    private data class StoredOverlayPrefs(
        val opacity: Float = 0.55f,
        val filters: StoredFilters = StoredFilters(),
    )

    companion object {
        private val KEY_CALIBRATION = stringPreferencesKey("calibration_json")
        private val KEY_SURFACE = stringPreferencesKey("surface_json")
        private val KEY_GRID = stringPreferencesKey("grid_json")
        private val KEY_OVERLAY = stringPreferencesKey("overlay_json")
        private const val WRITE_DEBOUNCE_MS = 180L
    }
}
