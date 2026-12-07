package com.drawingbuddy.ui.overlay

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.drawingbuddy.R
import com.drawingbuddy.core.image.GridMode
import com.drawingbuddy.core.image.GridSettings
import com.drawingbuddy.core.image.OverlayFilterSettings
import com.drawingbuddy.core.image.SurfaceSettings
import com.drawingbuddy.core.image.SurfaceUnit
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val GRID_COLOR_OPTIONS = listOf(
    0xCCFFFFFF,
    0xCC00E5FF,
    0xCCFFD54F,
    0xCCFF5252,
    0xCC69F0AE,
    0xCC000000,
)

@Composable
fun OverlayVisibilityAndLockButtons(
    isOverlayVisible: Boolean,
    isOverlayLocked: Boolean,
    onToggleVisibility: () -> Unit,
    onToggleLock: () -> Unit,
) {
    FilledTonalIconToggleButton(
        checked = !isOverlayVisible,
        onCheckedChange = { onToggleVisibility() },
        colors = IconButtonDefaults.filledTonalIconToggleButtonColors(
            checkedContainerColor = MaterialTheme.colorScheme.primary,
            checkedContentColor = MaterialTheme.colorScheme.onPrimary,
        ),
    ) {
        Icon(
            painter = painterResource(
                if (isOverlayVisible) R.drawable.ic_visibility else R.drawable.ic_visibility_off,
            ),
            contentDescription = stringResource(
                if (isOverlayVisible) R.string.hide_overlay else R.string.show_overlay,
            ),
        )
    }

    Spacer(modifier = Modifier.width(4.dp))
    FilledTonalIconToggleButton(
        checked = isOverlayLocked,
        onCheckedChange = { onToggleLock() },
        colors = IconButtonDefaults.filledTonalIconToggleButtonColors(
            checkedContainerColor = MaterialTheme.colorScheme.primary,
            checkedContentColor = MaterialTheme.colorScheme.onPrimary,
        ),
    ) {
        Icon(
            painter = painterResource(
                if (isOverlayLocked) R.drawable.ic_lock else R.drawable.ic_lock_open,
            ),
            contentDescription = stringResource(
                if (isOverlayLocked) R.string.unlock_overlay else R.string.lock_overlay,
            ),
        )
    }
}

@Composable
fun OverlayTabContent(
    opacity: Float,
    isFlipped: Boolean,
    isLocked: Boolean,
    onOpacityChanged: (Float) -> Unit,
    onToggleFlip: () -> Unit,
    onResetTransform: () -> Unit,
) {
    Column {
        LabeledSliderRow(
            label = stringResource(R.string.opacity_label),
            value = opacity,
            valueRange = 0f..1f,
            valueText = "${(opacity * 100).roundToInt()}%",
            onValueChange = onOpacityChanged,
        )

        Spacer(modifier = Modifier.height(6.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (isFlipped) {
                Button(
                    onClick = onToggleFlip,
                    enabled = !isLocked,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_flip),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(text = stringResource(R.string.flip_overlay))
                }
            } else {
                OutlinedButton(
                    onClick = onToggleFlip,
                    enabled = !isLocked,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_flip),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(text = stringResource(R.string.flip_overlay))
                }
            }

            FilledTonalIconButton(
                onClick = onResetTransform,
                enabled = !isLocked,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_reset),
                    contentDescription = stringResource(R.string.reset_overlay),
                )
            }
        }
    }
}

@Composable
fun FiltersTabContent(
    filters: OverlayFilterSettings,
    onBrightnessChanged: (Float) -> Unit,
    onContrastChanged: (Float) -> Unit,
    onSaturationChanged: (Float) -> Unit,
    onToggleGrayscale: () -> Unit,
    onToggleInvert: () -> Unit,
    onToggleLineArt: () -> Unit,
    onLineArtThresholdChanged: (Float) -> Unit,
    onTogglePosterize: () -> Unit,
    onPosterizeLevelsChanged: (Int) -> Unit,
    onResetFilters: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 240.dp)
            .verticalScroll(rememberScrollState()),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
        ) {
            FilterChip(
                selected = filters.isGrayscale,
                onClick = onToggleGrayscale,
                label = { Text(stringResource(R.string.grayscale_label)) },
            )
            FilterChip(
                selected = filters.isInverted,
                onClick = onToggleInvert,
                label = { Text(stringResource(R.string.invert_label)) },
            )
            FilterChip(
                selected = filters.isLineArt,
                onClick = onToggleLineArt,
                label = { Text(stringResource(R.string.line_art_label)) },
            )
            FilterChip(
                selected = filters.posterizeLevels != null,
                onClick = onTogglePosterize,
                label = { Text(stringResource(R.string.posterize_label)) },
            )
        }

        if (filters.isLineArt) {
            LabeledSliderRow(
                label = stringResource(R.string.line_art_threshold_label),
                value = filters.lineArtThreshold,
                valueRange = 15f..240f,
                valueText = "${filters.lineArtThreshold.roundToInt()}",
                onValueChange = onLineArtThresholdChanged,
            )
        }

        filters.posterizeLevels?.let { levels ->
            LabeledSliderRow(
                label = stringResource(R.string.posterize_levels_label),
                value = levels.toFloat(),
                valueRange = 3f..8f,
                steps = 4,
                valueText = "$levels",
                onValueChange = { onPosterizeLevelsChanged(it.roundToInt()) },
            )
        }

        LabeledSliderRow(
            label = stringResource(R.string.brightness_label),
            value = filters.brightness,
            valueRange = -1f..1f,
            valueText = "${(filters.brightness * 100).roundToInt()}%",
            onValueChange = onBrightnessChanged,
        )

        LabeledSliderRow(
            label = stringResource(R.string.contrast_label),
            value = filters.contrast,
            valueRange = 0.2f..2.5f,
            valueText = String.format(Locale.US, "%.1fx", filters.contrast),
            onValueChange = onContrastChanged,
        )

        LabeledSliderRow(
            label = stringResource(R.string.saturation_label),
            value = filters.saturation,
            valueRange = 0f..2f,
            valueText = "${(filters.saturation * 100).roundToInt()}%",
            onValueChange = onSaturationChanged,
        )

        if (!filters.isIdentity) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onResetFilters) {
                    Text(text = stringResource(R.string.reset_filters))
                }
            }
        }
    }
}

@Composable
fun GridTabContent(
    grid: GridSettings,
    surface: SurfaceSettings,
    onGridModeChanged: (GridMode) -> Unit,
    onGridDivisionsChanged: (Int) -> Unit,
    onGridColorChanged: (Long) -> Unit,
    onGridThicknessChanged: (Float) -> Unit,
    onSurfaceWidthChanged: (Float) -> Unit,
    onSurfaceHeightChanged: (Float) -> Unit,
    onSurfaceUnitChanged: (SurfaceUnit) -> Unit,
    onToggleMatchSurfaceAspect: () -> Unit,
    onRealCellSizeChanged: (Float) -> Unit,
    onSectionRowsChanged: (Int) -> Unit,
    onSectionColsChanged: (Int) -> Unit,
    onSelectSectionTile: (Int, Int) -> Unit,
    onStepSectionTile: (Int) -> Unit,
    onToggleActiveSectionDone: () -> Unit,
    onClearCompletedSections: () -> Unit,
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 260.dp)
            .verticalScroll(rememberScrollState()),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
        ) {
            FilterChip(
                selected = grid.mode == GridMode.NONE,
                onClick = { onGridModeChanged(GridMode.NONE) },
                label = { Text(stringResource(R.string.grid_off)) },
            )
            FilterChip(
                selected = grid.mode == GridMode.THIRDS,
                onClick = { onGridModeChanged(GridMode.THIRDS) },
                label = { Text(stringResource(R.string.grid_thirds)) },
            )
            FilterChip(
                selected = grid.mode == GridMode.CUSTOM,
                onClick = { onGridModeChanged(GridMode.CUSTOM) },
                label = { Text(stringResource(R.string.grid_custom)) },
            )
            FilterChip(
                selected = grid.mode == GridMode.REAL_UNITS,
                onClick = { onGridModeChanged(GridMode.REAL_UNITS) },
                label = { Text(stringResource(R.string.grid_real_units)) },
            )
            FilterChip(
                selected = grid.mode == GridMode.SECTIONS,
                onClick = { onGridModeChanged(GridMode.SECTIONS) },
                label = { Text(stringResource(R.string.grid_sections)) },
            )
        }

        SurfaceSizeEditor(
            surface = surface,
            onWidthChanged = onSurfaceWidthChanged,
            onHeightChanged = onSurfaceHeightChanged,
            onUnitChanged = onSurfaceUnitChanged,
            onToggleMatchRatio = onToggleMatchSurfaceAspect,
        )

        grid.formatRealCellSummary(surface)?.let { summary ->
            Surface(
                color = Color(0xCC1B1E24),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = summary,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }

        when (grid.mode) {
            GridMode.NONE, GridMode.THIRDS -> Unit
            GridMode.CUSTOM -> {
                LabeledSliderRow(
                    label = stringResource(R.string.grid_size_label),
                    value = grid.divisions.toFloat(),
                    valueRange = 2f..12f,
                    steps = 9,
                    valueText = "${grid.divisions}x${grid.divisions}",
                    onValueChange = { onGridDivisionsChanged(it.roundToInt()) },
                )
            }
            GridMode.REAL_UNITS -> {
                RealCellSizeRow(
                    cellSize = grid.realCellSize,
                    unit = surface.unit,
                    onCellSizeChanged = onRealCellSizeChanged,
                )
            }
            GridMode.SECTIONS -> {
                SectionModeControls(
                    grid = grid,
                    onRowsChanged = onSectionRowsChanged,
                    onColsChanged = onSectionColsChanged,
                    onSelectTile = onSelectSectionTile,
                    onStepTile = onStepSectionTile,
                    onToggleDone = onToggleActiveSectionDone,
                    onClearDone = onClearCompletedSections,
                )
            }
        }

        if (grid.mode != GridMode.NONE) {
            LabeledSliderRow(
                label = stringResource(R.string.grid_thickness_label),
                value = grid.thicknessDp,
                valueRange = 0.5f..5f,
                valueText = String.format(Locale.US, "%.1fdp", grid.thicknessDp),
                onValueChange = onGridThicknessChanged,
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(R.string.grid_color_label),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Spacer(modifier = Modifier.width(14.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    for (colorArgb in GRID_COLOR_OPTIONS) {
                        val selected = grid.colorArgb == colorArgb
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .background(Color(colorArgb.toInt()))
                                .border(
                                    width = if (selected) 2.5.dp else 1.dp,
                                    color = if (selected) MaterialTheme.colorScheme.primary else Color(0x66FFFFFF),
                                    shape = CircleShape,
                                )
                                .clickable { onGridColorChanged(colorArgb) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SurfaceSizeEditor(
    surface: SurfaceSettings,
    onWidthChanged: (Float) -> Unit,
    onHeightChanged: (Float) -> Unit,
    onUnitChanged: (SurfaceUnit) -> Unit,
    onToggleMatchRatio: () -> Unit,
) {
    var widthText by remember { mutableStateOf(formatDimensionInput(surface.width)) }
    var heightText by remember { mutableStateOf(formatDimensionInput(surface.height)) }

    LaunchedEffect(surface.width) {
        if (widthText.toFloatOrNull() != surface.width) {
            widthText = formatDimensionInput(surface.width)
        }
    }
    LaunchedEffect(surface.height) {
        if (heightText.toFloatOrNull() != surface.height) {
            heightText = formatDimensionInput(surface.height)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = stringResource(R.string.surface_size_label),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onBackground,
            )
            OutlinedTextField(
                value = widthText,
                onValueChange = { raw ->
                    widthText = raw
                    raw.toFloatOrNull()?.takeIf { it > 0f }?.let(onWidthChanged)
                },
                placeholder = { Text(stringResource(R.string.surface_width_hint)) },
                singleLine = true,
                textStyle = MaterialTheme.typography.labelMedium,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.width(68.dp),
            )
            Text(
                text = "×",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = heightText,
                onValueChange = { raw ->
                    heightText = raw
                    raw.toFloatOrNull()?.takeIf { it > 0f }?.let(onHeightChanged)
                },
                placeholder = { Text(stringResource(R.string.surface_height_hint)) },
                singleLine = true,
                textStyle = MaterialTheme.typography.labelMedium,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.width(68.dp),
            )
            Spacer(modifier = Modifier.weight(1f))
            FilterChip(
                selected = surface.matchSurfaceAspect,
                onClick = onToggleMatchRatio,
                label = { Text(stringResource(R.string.surface_lock_ratio)) },
            )
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            for (unit in SurfaceUnit.entries) {
                FilterChip(
                    selected = surface.unit == unit,
                    onClick = { onUnitChanged(unit) },
                    label = { Text(unit.symbol) },
                )
            }
        }
    }
}

@Composable
private fun RealCellSizeRow(
    cellSize: Float,
    unit: SurfaceUnit,
    onCellSizeChanged: (Float) -> Unit,
) {
    var cellText by remember { mutableStateOf(formatDimensionInput(cellSize)) }
    LaunchedEffect(cellSize) {
        if (cellText.toFloatOrNull() != cellSize) {
            cellText = formatDimensionInput(cellSize)
        }
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = stringResource(R.string.real_cell_size_label),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Spacer(modifier = Modifier.weight(1f))
        OutlinedButton(
            onClick = { onCellSizeChanged((cellSize - unit.stepSize).coerceAtLeast(0.2f)) },
        ) {
            Text("-")
        }
        OutlinedTextField(
            value = cellText,
            onValueChange = { raw ->
                cellText = raw
                raw.toFloatOrNull()?.takeIf { it >= 0.2f }?.let(onCellSizeChanged)
            },
            singleLine = true,
            suffix = { Text(unit.symbol, style = MaterialTheme.typography.labelSmall) },
            textStyle = MaterialTheme.typography.labelMedium,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            modifier = Modifier.width(96.dp),
        )
        OutlinedButton(
            onClick = { onCellSizeChanged((cellSize + unit.stepSize).coerceAtMost(500f)) },
        ) {
            Text("+")
        }
    }
}

@Composable
private fun SectionModeControls(
    grid: GridSettings,
    onRowsChanged: (Int) -> Unit,
    onColsChanged: (Int) -> Unit,
    onSelectTile: (Int, Int) -> Unit,
    onStepTile: (Int) -> Unit,
    onToggleDone: () -> Unit,
    onClearDone: () -> Unit,
) {
    val rows = grid.sectionRows.coerceIn(1, 12)
    val cols = grid.sectionCols.coerceIn(1, 12)
    val activeRow = grid.activeSectionRow.coerceIn(0, rows - 1)
    val activeCol = grid.activeSectionCol.coerceIn(0, cols - 1)
    val activeDone = grid.isTileCompleted(activeRow, activeCol)

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            IntStepperChip(
                label = stringResource(R.string.section_rows_label),
                value = rows,
                min = 1,
                max = 12,
                onValueChange = onRowsChanged,
                modifier = Modifier.weight(1f),
            )
            IntStepperChip(
                label = stringResource(R.string.section_cols_label),
                value = cols,
                min = 1,
                max = 12,
                onValueChange = onColsChanged,
                modifier = Modifier.weight(1f),
            )
        }

        Column(
            verticalArrangement = Arrangement.spacedBy(3.dp),
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0x800B0D11), RoundedCornerShape(10.dp))
                .padding(6.dp),
        ) {
            for (r in 0 until rows) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    for (c in 0 until cols) {
                        val isActive = r == activeRow && c == activeCol
                        val isDone = grid.isTileCompleted(r, c)
                        val bg = when {
                            isActive && isDone -> Color(0xFF2D6A4F)
                            isActive -> MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                            isDone -> Color(0x4D69F0AE)
                            else -> Color(0xFF1A1D24)
                        }
                        val borderColor = if (isActive) {
                            MaterialTheme.colorScheme.primary
                        } else if (isDone) {
                            Color(0xAA69F0AE)
                        } else {
                            Color(0x33FFFFFF)
                        }
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .weight(1f)
                                .height(22.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(bg)
                                .border(
                                    width = if (isActive) 1.5.dp else 1.dp,
                                    color = borderColor,
                                    shape = RoundedCornerShape(4.dp),
                                )
                                .clickable { onSelectTile(r, c) },
                        ) {
                            Text(
                                text = if (isDone) "✓" else "${r + 1},${c + 1}",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isDone) Color(0xFF69F0AE) else MaterialTheme.colorScheme.onBackground,
                            )
                        }
                    }
                }
            }
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            OutlinedButton(onClick = { onStepTile(-1) }) {
                Text(stringResource(R.string.section_prev))
            }
            OutlinedButton(onClick = { onStepTile(1) }) {
                Text(stringResource(R.string.section_next))
            }
            Button(
                onClick = onToggleDone,
                modifier = Modifier.weight(1f),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_check),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = stringResource(
                        if (activeDone) R.string.section_undo_done else R.string.section_mark_done,
                    ),
                )
            }
        }

        if (grid.completedSections.isNotEmpty()) {
            Row(
                horizontalArrangement = Arrangement.End,
                modifier = Modifier.fillMaxWidth(),
            ) {
                TextButton(onClick = onClearDone) {
                    Text(stringResource(R.string.section_clear_done))
                }
            }
        }
    }
}

@Composable
private fun IntStepperChip(
    label: String,
    value: Int,
    min: Int,
    max: Int,
    onValueChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = modifier
            .background(Color(0x991A1D24), RoundedCornerShape(10.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            TextButton(
                enabled = value > min,
                onClick = { onValueChange((value - 1).coerceAtLeast(min)) },
            ) {
                Text("-")
            }
            Text(
                text = "$value",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onBackground,
            )
            TextButton(
                enabled = value < max,
                onClick = { onValueChange((value + 1).coerceAtMost(max)) },
            ) {
                Text("+")
            }
        }
    }
}

private fun formatDimensionInput(value: Float): String {
    val rounded = (value * 10f).roundToInt() / 10f
    return if (rounded == rounded.roundToInt().toFloat()) {
        rounded.roundToInt().toString()
    } else {
        String.format(Locale.US, "%.1f", rounded)
    }
}

@Composable
fun ScreenLockOverlay(
    onUnlock: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(enabled = true) {
        // Swallow back navigation while screen lock is active.
    }

    var holdProgress by remember { mutableFloatStateOf(0f) }
    var showHint by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(showHint) {
        if (showHint) {
            delay(2000L)
            showHint = false
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent().changes.forEach { it.consume() }
                    }
                }
            },
    ) {
        Column(
            horizontalAlignment = Alignment.End,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .statusBarsPadding()
                .padding(16.dp),
        ) {
            Surface(
                color = Color(0xCC121418),
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onPress = {
                                showHint = false
                                val job = scope.launch {
                                    val steps = 24
                                    val stepMs = 600L / steps
                                    for (i in 1..steps) {
                                        delay(stepMs)
                                        holdProgress = i / steps.toFloat()
                                    }
                                    onUnlock()
                                }
                                val released = tryAwaitRelease()
                                if (job.isActive) {
                                    job.cancel()
                                    holdProgress = 0f
                                    if (released) {
                                        showHint = true
                                    }
                                }
                            },
                        )
                    },
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        if (holdProgress > 0f) {
                            CircularProgressIndicator(
                                progress = { holdProgress },
                                strokeWidth = 2.5.dp,
                                modifier = Modifier.size(28.dp),
                            )
                        }
                        Icon(
                            painter = painterResource(R.drawable.ic_screen_lock),
                            contentDescription = stringResource(R.string.hold_to_unlock),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.hold_to_unlock),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                }
            }

            if (showHint) {
                Spacer(modifier = Modifier.height(6.dp))
                Surface(
                    color = Color(0xCC0E0F12),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.screen_locked_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

@Composable
fun LabeledSliderRow(
    label: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    valueText: String,
    onValueChange: (Float) -> Unit,
    steps: Int = 0,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.width(88.dp),
        )
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            steps = steps,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = valueText,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(50.dp),
            textAlign = TextAlign.End,
        )
    }
}
