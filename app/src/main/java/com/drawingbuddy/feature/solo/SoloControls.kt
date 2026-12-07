package com.drawingbuddy.feature.solo

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.drawingbuddy.R
import com.drawingbuddy.core.overlay.OverlayController
import com.drawingbuddy.core.overlay.OverlayPanelTab
import com.drawingbuddy.ui.overlay.FiltersTabContent
import com.drawingbuddy.ui.overlay.GridTabContent
import com.drawingbuddy.ui.overlay.OverlayTabContent
import com.drawingbuddy.ui.overlay.OverlayVisibilityAndLockButtons

@Composable
internal fun SoloTopBar(
    hasImage: Boolean,
    isOverlayVisible: Boolean,
    isOverlayLocked: Boolean,
    hasFlashUnit: Boolean,
    isFlashlightOn: Boolean,
    isSavingSnapshot: Boolean,
    isTimeLapseRecording: Boolean,
    isTimeLapseSaving: Boolean,
    onNavigateBack: () -> Unit,
    onImportClick: () -> Unit,
    onToggleVisibility: () -> Unit,
    onToggleLock: () -> Unit,
    onToggleFlashlight: () -> Unit,
    onSnapshotClick: () -> Unit,
    onToggleTimeLapse: () -> Unit,
    onSaveSessionClick: () -> Unit,
    onEnableScreenLock: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(Color(0x990E0F12))
            .statusBarsPadding()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onNavigateBack) {
            Icon(
                painter = painterResource(R.drawable.ic_arrow_back),
                contentDescription = stringResource(R.string.back),
                tint = MaterialTheme.colorScheme.onBackground,
            )
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState()),
        ) {
            Spacer(modifier = Modifier.weight(1f, fill = false))

            FilledTonalButton(onClick = onImportClick) {
                Icon(
                    painter = painterResource(R.drawable.ic_add_photo),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(text = stringResource(R.string.import_image))
            }

            if (hasImage) {
                OverlayVisibilityAndLockButtons(
                    isOverlayVisible = isOverlayVisible,
                    isOverlayLocked = isOverlayLocked,
                    onToggleVisibility = onToggleVisibility,
                    onToggleLock = onToggleLock,
                )
            }

            FilledTonalIconButton(
                enabled = !isSavingSnapshot,
                onClick = onSnapshotClick,
            ) {
                if (isSavingSnapshot) {
                    CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                } else {
                    Icon(
                        painter = painterResource(R.drawable.ic_snapshot),
                        contentDescription = stringResource(R.string.snapshot_save),
                    )
                }
            }

            FilledTonalIconToggleButton(
                checked = isTimeLapseRecording,
                enabled = !isTimeLapseSaving,
                onCheckedChange = { onToggleTimeLapse() },
                colors = IconButtonDefaults.filledTonalIconToggleButtonColors(
                    checkedContainerColor = Color(0xFFFF5252),
                    checkedContentColor = Color.White,
                ),
            ) {
                Icon(
                    painter = painterResource(
                        if (isTimeLapseRecording) R.drawable.ic_stop else R.drawable.ic_videocam,
                    ),
                    contentDescription = stringResource(
                        if (isTimeLapseRecording) R.string.timelapse_stop else R.string.timelapse_start,
                    ),
                )
            }

            FilledTonalIconButton(onClick = onSaveSessionClick) {
                Icon(
                    painter = painterResource(R.drawable.ic_save),
                    contentDescription = stringResource(R.string.save_session),
                )
            }

            FilledTonalIconToggleButton(
                checked = isFlashlightOn,
                enabled = hasFlashUnit,
                onCheckedChange = { onToggleFlashlight() },
                colors = IconButtonDefaults.filledTonalIconToggleButtonColors(
                    checkedContainerColor = MaterialTheme.colorScheme.primary,
                    checkedContentColor = MaterialTheme.colorScheme.onPrimary,
                ),
            ) {
                Icon(
                    painter = painterResource(
                        if (isFlashlightOn) R.drawable.ic_flash_on else R.drawable.ic_flash_off,
                    ),
                    contentDescription = stringResource(
                        if (isFlashlightOn) R.string.flashlight_on else R.string.flashlight_off,
                    ),
                )
            }

            FilledTonalIconButton(onClick = onEnableScreenLock) {
                Icon(
                    painter = painterResource(R.drawable.ic_screen_lock),
                    contentDescription = stringResource(R.string.screen_lock),
                )
            }
        }
    }
}

@Composable
internal fun SoloControlDock(
    uiState: SoloUiState,
    overlayController: OverlayController,
    onSelectTab: (OverlayPanelTab) -> Unit,
    onToggleExpanded: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val overlay = uiState.overlay
    val hasImage = overlay.imageMeta != null
    val effectiveTab = if (!hasImage && uiState.activeTab != OverlayPanelTab.GRID) {
        OverlayPanelTab.GRID
    } else {
        uiState.activeTab
    }
    val showExpandedBody = uiState.isPanelExpanded && (hasImage || effectiveTab == OverlayPanelTab.GRID)

    Surface(
        color = Color(0xCC121418),
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    FilterChip(
                        selected = uiState.isPanelExpanded && effectiveTab == OverlayPanelTab.OVERLAY,
                        enabled = hasImage,
                        onClick = { onSelectTab(OverlayPanelTab.OVERLAY) },
                        label = { Text(stringResource(R.string.tab_overlay)) },
                    )
                    FilterChip(
                        selected = uiState.isPanelExpanded && effectiveTab == OverlayPanelTab.FILTERS,
                        enabled = hasImage,
                        onClick = { onSelectTab(OverlayPanelTab.FILTERS) },
                        label = { Text(stringResource(R.string.tab_filters)) },
                    )
                    FilterChip(
                        selected = uiState.isPanelExpanded && effectiveTab == OverlayPanelTab.GRID,
                        onClick = { onSelectTab(OverlayPanelTab.GRID) },
                        label = { Text(stringResource(R.string.tab_grid)) },
                    )
                }

                IconButton(onClick = onToggleExpanded) {
                    Icon(
                        painter = painterResource(
                            if (uiState.isPanelExpanded) R.drawable.ic_expand_more else R.drawable.ic_expand_less,
                        ),
                        contentDescription = stringResource(
                            if (uiState.isPanelExpanded) R.string.collapse_controls else R.string.expand_controls,
                        ),
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
            }

            if (showExpandedBody) {
                Spacer(modifier = Modifier.height(6.dp))
                when (effectiveTab) {
                    OverlayPanelTab.OVERLAY -> OverlayTabContent(
                        opacity = overlay.opacity,
                        isFlipped = overlay.transform.isFlippedHorizontal,
                        isLocked = overlay.isOverlayLocked,
                        onOpacityChanged = overlayController::onOpacityChanged,
                        onToggleFlip = overlayController::onToggleFlip,
                        onResetTransform = overlayController::onResetTransform,
                    )
                    OverlayPanelTab.FILTERS -> FiltersTabContent(
                        filters = overlay.filters,
                        onBrightnessChanged = overlayController::onBrightnessChanged,
                        onContrastChanged = overlayController::onContrastChanged,
                        onSaturationChanged = overlayController::onSaturationChanged,
                        onToggleGrayscale = overlayController::onToggleGrayscale,
                        onToggleInvert = overlayController::onToggleInvert,
                        onToggleLineArt = overlayController::onToggleLineArt,
                        onLineArtThresholdChanged = overlayController::onLineArtThresholdChanged,
                        onTogglePosterize = overlayController::onTogglePosterize,
                        onPosterizeLevelsChanged = overlayController::onPosterizeLevelsChanged,
                        onResetFilters = overlayController::onResetFilters,
                    )
                    OverlayPanelTab.GRID -> GridTabContent(
                        grid = overlay.grid,
                        surface = overlay.surface,
                        onGridModeChanged = overlayController::onGridModeChanged,
                        onGridDivisionsChanged = overlayController::onGridDivisionsChanged,
                        onGridColorChanged = overlayController::onGridColorChanged,
                        onGridThicknessChanged = overlayController::onGridThicknessChanged,
                        onSurfaceWidthChanged = overlayController::onSurfaceWidthChanged,
                        onSurfaceHeightChanged = overlayController::onSurfaceHeightChanged,
                        onSurfaceUnitChanged = overlayController::onSurfaceUnitChanged,
                        onToggleMatchSurfaceAspect = overlayController::onToggleMatchSurfaceAspect,
                        onRealCellSizeChanged = overlayController::onRealCellSizeChanged,
                        onSectionRowsChanged = overlayController::onSectionRowsChanged,
                        onSectionColsChanged = overlayController::onSectionColsChanged,
                        onSelectSectionTile = overlayController::onSelectSectionTile,
                        onStepSectionTile = overlayController::onStepSectionTile,
                        onToggleActiveSectionDone = overlayController::onToggleActiveSectionDone,
                        onClearCompletedSections = overlayController::onClearCompletedSections,
                    )
                }
            }
        }
    }
}
