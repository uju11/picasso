package com.drawingbuddy.feature.viewer

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import com.drawingbuddy.core.network.DataChannelMessage.EyeCameraStatus
import com.drawingbuddy.core.network.StreamLinkState
import com.drawingbuddy.core.overlay.OverlayController
import com.drawingbuddy.core.overlay.OverlayTransform
import com.drawingbuddy.ui.components.StreamStatusPill
import com.drawingbuddy.ui.overlay.FiltersTabContent
import com.drawingbuddy.ui.overlay.GridTabContent
import com.drawingbuddy.ui.overlay.LabeledSliderRow
import com.drawingbuddy.ui.overlay.OverlayTabContent
import com.drawingbuddy.ui.overlay.OverlayVisibilityAndLockButtons
import java.util.Locale

private val RESOLUTION_OPTIONS = listOf(480, 720, 1080)
private val FPS_OPTIONS = listOf(15, 24, 30)

@Composable
internal fun ViewerTopBar(
    linkState: StreamLinkState,
    latencyMs: Int?,
    isScanning: Boolean,
    hasOverlayImage: Boolean,
    isOverlayVisible: Boolean,
    isOverlayLocked: Boolean,
    isFrozen: Boolean,
    isCalibrated: Boolean,
    isCalibrating: Boolean,
    isDataChannelOpen: Boolean = false,
    isLoadingDetail: Boolean = false,
    isSavingSnapshot: Boolean = false,
    isTimeLapseRecording: Boolean = false,
    isTimeLapseSaving: Boolean = false,
    onNavigateBack: () -> Unit,
    onImportClick: () -> Unit,
    onToggleOverlayVisibility: () -> Unit,
    onToggleOverlayLock: () -> Unit,
    onToggleFreeze: () -> Unit,
    onToggleCalibrate: () -> Unit,
    onRefreshDetail: () -> Unit = {},
    onSnapshotClick: () -> Unit = {},
    onToggleTimeLapse: () -> Unit = {},
    onSaveSessionClick: () -> Unit = {},
    onEnableScreenLock: () -> Unit,
    onRescan: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(Color(0x990E0F12))
            .statusBarsPadding()
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            IconButton(onClick = onNavigateBack) {
                Icon(
                    painter = painterResource(R.drawable.ic_arrow_back),
                    contentDescription = stringResource(R.string.back),
                    tint = MaterialTheme.colorScheme.onBackground,
                )
            }
            Spacer(modifier = Modifier.width(4.dp))
            StreamStatusPill(
                linkState = linkState,
                latencyMs = latencyMs,
                showLatency = true,
            )
            Spacer(modifier = Modifier.weight(1f))
            if (!isScanning) {
                FilledTonalButton(onClick = onRescan) {
                    Text(text = stringResource(R.string.viewer_rescan))
                }
            }
        }

        if (!isScanning) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(top = 4.dp),
            ) {
                FilledTonalButton(onClick = onImportClick) {
                    Icon(
                        painter = painterResource(R.drawable.ic_add_photo),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(text = stringResource(R.string.import_image))
                }

                if (hasOverlayImage) {
                    OverlayVisibilityAndLockButtons(
                        isOverlayVisible = isOverlayVisible,
                        isOverlayLocked = isOverlayLocked,
                        onToggleVisibility = onToggleOverlayVisibility,
                        onToggleLock = onToggleOverlayLock,
                    )
                }

                FilledTonalIconToggleButton(
                    checked = isFrozen,
                    onCheckedChange = { onToggleFreeze() },
                    colors = IconButtonDefaults.filledTonalIconToggleButtonColors(
                        checkedContainerColor = MaterialTheme.colorScheme.primary,
                        checkedContentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_freeze),
                        contentDescription = stringResource(
                            if (isFrozen) R.string.unfreeze_frame else R.string.freeze_frame,
                        ),
                    )
                }

                FilledTonalIconToggleButton(
                    checked = isCalibrated || isCalibrating,
                    onCheckedChange = { onToggleCalibrate() },
                    colors = IconButtonDefaults.filledTonalIconToggleButtonColors(
                        checkedContainerColor = MaterialTheme.colorScheme.primary,
                        checkedContentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_calibrate),
                        contentDescription = stringResource(R.string.calibrate),
                    )
                }

                FilledTonalButton(
                    enabled = isDataChannelOpen && !isLoadingDetail && !isCalibrating,
                    onClick = onRefreshDetail,
                ) {
                    if (isLoadingDetail) {
                        CircularProgressIndicator(
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(16.dp),
                        )
                    } else {
                        Icon(
                            painter = painterResource(R.drawable.ic_reset),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(text = stringResource(R.string.refresh_detail))
                }

                FilledTonalIconButton(
                    enabled = !isSavingSnapshot && !isCalibrating,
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
                    enabled = !isTimeLapseSaving && !isCalibrating,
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

                FilledTonalIconButton(onClick = onEnableScreenLock) {
                    Icon(
                        painter = painterResource(R.drawable.ic_screen_lock),
                        contentDescription = stringResource(R.string.screen_lock),
                    )
                }
            }
        }
    }
}

@Composable
internal fun ViewerControlDock(
    uiState: ViewerUiState,
    effectiveGestureTarget: ViewerGestureTarget,
    overlayController: OverlayController,
    onSelectTab: (ViewerPanelTab) -> Unit,
    onToggleExpanded: () -> Unit,
    onSelectGestureTarget: (ViewerGestureTarget) -> Unit,
    onToggleFreeze: () -> Unit,
    onRotateStream90: () -> Unit,
    onToggleStreamFlip: () -> Unit,
    onResetStreamTransform: () -> Unit,
    onEnterCalibration: () -> Unit,
    onResetCalibration: () -> Unit,
    onRefreshDetail: () -> Unit,
    onDismissDetail: () -> Unit,
    onRemoteZoomChanged: (Float) -> Unit,
    onRemoteToggleFocusLock: () -> Unit,
    onRemoteToggleExposureLock: () -> Unit,
    onRemoteToggleTorch: () -> Unit,
    onRemoteResolutionSelected: (Int) -> Unit,
    onRemoteFpsSelected: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val overlay = uiState.overlay
    val hasImage = overlay.imageMeta != null
    val effectiveTab = if (!hasImage && (uiState.activeTab == ViewerPanelTab.OVERLAY || uiState.activeTab == ViewerPanelTab.FILTERS)) {
        ViewerPanelTab.STREAM
    } else {
        uiState.activeTab
    }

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
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                ) {
                    FilterChip(
                        selected = uiState.isPanelExpanded && effectiveTab == ViewerPanelTab.STREAM,
                        onClick = { onSelectTab(ViewerPanelTab.STREAM) },
                        label = { Text(stringResource(R.string.tab_stream)) },
                    )
                    FilterChip(
                        selected = uiState.isPanelExpanded && effectiveTab == ViewerPanelTab.REMOTE,
                        onClick = { onSelectTab(ViewerPanelTab.REMOTE) },
                        label = { Text(stringResource(R.string.tab_remote)) },
                    )
                    FilterChip(
                        selected = uiState.isPanelExpanded && effectiveTab == ViewerPanelTab.OVERLAY,
                        enabled = hasImage,
                        onClick = { onSelectTab(ViewerPanelTab.OVERLAY) },
                        label = { Text(stringResource(R.string.tab_overlay)) },
                    )
                    FilterChip(
                        selected = uiState.isPanelExpanded && effectiveTab == ViewerPanelTab.FILTERS,
                        enabled = hasImage,
                        onClick = { onSelectTab(ViewerPanelTab.FILTERS) },
                        label = { Text(stringResource(R.string.tab_filters)) },
                    )
                    FilterChip(
                        selected = uiState.isPanelExpanded && effectiveTab == ViewerPanelTab.GRID,
                        onClick = { onSelectTab(ViewerPanelTab.GRID) },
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

            if (hasImage && !overlay.isOverlayLocked && overlay.isOverlayVisible) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 2.dp),
                ) {
                    FilterChip(
                        selected = effectiveGestureTarget == ViewerGestureTarget.STREAM,
                        onClick = { onSelectGestureTarget(ViewerGestureTarget.STREAM) },
                        label = { Text(stringResource(R.string.target_stream)) },
                    )
                    FilterChip(
                        selected = effectiveGestureTarget == ViewerGestureTarget.OVERLAY,
                        onClick = { onSelectGestureTarget(ViewerGestureTarget.OVERLAY) },
                        label = { Text(stringResource(R.string.target_overlay)) },
                    )
                }
            }

            if (uiState.isPanelExpanded) {
                Spacer(modifier = Modifier.height(6.dp))
                when (effectiveTab) {
                    ViewerPanelTab.STREAM -> StreamTabContent(
                        streamTransform = uiState.streamTransform,
                        isFrozen = uiState.isFrozen,
                        isCalibrated = uiState.calibration.isCalibrated,
                        isDataChannelOpen = uiState.isDataChannelOpen,
                        isLoadingDetail = uiState.isLoadingDetail,
                        hasDetailSlice = uiState.detailSlice != null,
                        onToggleFreeze = onToggleFreeze,
                        onRotate90 = onRotateStream90,
                        onToggleFlip = onToggleStreamFlip,
                        onResetView = onResetStreamTransform,
                        onEnterCalibration = onEnterCalibration,
                        onResetCalibration = onResetCalibration,
                        onRefreshDetail = onRefreshDetail,
                        onDismissDetail = onDismissDetail,
                    )
                    ViewerPanelTab.REMOTE -> RemoteEyeTabContent(
                        isChannelOpen = uiState.isDataChannelOpen,
                        status = uiState.eyeCameraStatus,
                        onZoomChanged = onRemoteZoomChanged,
                        onToggleFocusLock = onRemoteToggleFocusLock,
                        onToggleExposureLock = onRemoteToggleExposureLock,
                        onToggleTorch = onRemoteToggleTorch,
                        onResolutionSelected = onRemoteResolutionSelected,
                        onFpsSelected = onRemoteFpsSelected,
                    )
                    ViewerPanelTab.OVERLAY -> OverlayTabContent(
                        opacity = overlay.opacity,
                        isFlipped = overlay.transform.isFlippedHorizontal,
                        isLocked = overlay.isOverlayLocked,
                        onOpacityChanged = overlayController::onOpacityChanged,
                        onToggleFlip = overlayController::onToggleFlip,
                        onResetTransform = overlayController::onResetTransform,
                    )
                    ViewerPanelTab.FILTERS -> FiltersTabContent(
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
                    ViewerPanelTab.GRID -> GridTabContent(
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

@Composable
private fun StreamTabContent(
    streamTransform: OverlayTransform,
    isFrozen: Boolean,
    isCalibrated: Boolean,
    isDataChannelOpen: Boolean,
    isLoadingDetail: Boolean,
    hasDetailSlice: Boolean,
    onToggleFreeze: () -> Unit,
    onRotate90: () -> Unit,
    onToggleFlip: () -> Unit,
    onResetView: () -> Unit,
    onEnterCalibration: () -> Unit,
    onResetCalibration: () -> Unit,
    onRefreshDetail: () -> Unit,
    onDismissDetail: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = String.format(Locale.US, "Zoom %.1fx • %.0f°", streamTransform.scale, streamTransform.rotationDegrees),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(onClick = onResetView) {
                Icon(
                    painter = painterResource(R.drawable.ic_reset),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(text = stringResource(R.string.reset_view))
            }
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Button(
                enabled = isDataChannelOpen && !isLoadingDetail,
                onClick = onRefreshDetail,
                modifier = Modifier.weight(1f),
            ) {
                if (isLoadingDetail) {
                    CircularProgressIndicator(
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(16.dp),
                    )
                } else {
                    Icon(
                        painter = painterResource(R.drawable.ic_reset),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
                Text(text = stringResource(R.string.refresh_detail))
            }
            if (hasDetailSlice) {
                OutlinedButton(onClick = onDismissDetail) {
                    Text(text = stringResource(R.string.clear_detail))
                }
            }
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (isCalibrated) {
                Button(onClick = onEnterCalibration, modifier = Modifier.weight(1f)) {
                    Icon(
                        painter = painterResource(R.drawable.ic_calibrate),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(text = stringResource(R.string.calibrate))
                }
                OutlinedButton(onClick = onResetCalibration, modifier = Modifier.weight(1f)) {
                    Icon(
                        painter = painterResource(R.drawable.ic_reset),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(text = stringResource(R.string.calibration_reset))
                }
            } else {
                OutlinedButton(onClick = onEnterCalibration, modifier = Modifier.fillMaxWidth()) {
                    Icon(
                        painter = painterResource(R.drawable.ic_calibrate),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(text = stringResource(R.string.calibrate))
                }
            }
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (isFrozen) {
                Button(onClick = onToggleFreeze, modifier = Modifier.weight(1f)) {
                    Icon(
                        painter = painterResource(R.drawable.ic_freeze),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(text = stringResource(R.string.unfreeze_frame))
                }
            } else {
                OutlinedButton(onClick = onToggleFreeze, modifier = Modifier.weight(1f)) {
                    Icon(
                        painter = painterResource(R.drawable.ic_freeze),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(text = stringResource(R.string.freeze_frame))
                }
            }

            OutlinedButton(onClick = onRotate90, modifier = Modifier.weight(1f)) {
                Icon(
                    painter = painterResource(R.drawable.ic_rotate_right),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(text = stringResource(R.string.rotate_90))
            }

            if (streamTransform.isFlippedHorizontal) {
                Button(onClick = onToggleFlip, modifier = Modifier.weight(1f)) {
                    Icon(
                        painter = painterResource(R.drawable.ic_flip),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(text = stringResource(R.string.flip_overlay))
                }
            } else {
                OutlinedButton(onClick = onToggleFlip, modifier = Modifier.weight(1f)) {
                    Icon(
                        painter = painterResource(R.drawable.ic_flip),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(text = stringResource(R.string.flip_overlay))
                }
            }
        }
    }
}

@Composable
private fun RemoteEyeTabContent(
    isChannelOpen: Boolean,
    status: EyeCameraStatus,
    onZoomChanged: (Float) -> Unit,
    onToggleFocusLock: () -> Unit,
    onToggleExposureLock: () -> Unit,
    onToggleTorch: () -> Unit,
    onResolutionSelected: (Int) -> Unit,
    onFpsSelected: (Int) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 240.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (!isChannelOpen) {
            Text(
                text = stringResource(R.string.remote_waiting_channel),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        val maxZoom = status.maxZoomRatio.coerceAtLeast(status.minZoomRatio + 0.1f)
        LabeledSliderRow(
            label = stringResource(R.string.remote_zoom_label),
            value = status.zoomRatio.coerceIn(status.minZoomRatio, maxZoom),
            valueRange = status.minZoomRatio..maxZoom,
            valueText = String.format(Locale.US, "%.1fx", status.zoomRatio),
            onValueChange = { if (isChannelOpen) onZoomChanged(it) },
        )

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
        ) {
            FilterChip(
                selected = status.isFocusLocked,
                enabled = isChannelOpen,
                onClick = onToggleFocusLock,
                label = { Text(stringResource(R.string.remote_focus_lock)) },
            )
            FilterChip(
                selected = status.isExposureLocked,
                enabled = isChannelOpen,
                onClick = onToggleExposureLock,
                label = { Text(stringResource(R.string.remote_exposure_lock)) },
            )
            FilterChip(
                selected = status.isTorchOn,
                enabled = isChannelOpen && status.hasFlashUnit,
                onClick = onToggleTorch,
                label = { Text(stringResource(R.string.remote_torch)) },
            )
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = stringResource(R.string.remote_resolution_label),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.width(76.dp),
            )
            for (resHeight in RESOLUTION_OPTIONS) {
                FilterChip(
                    selected = status.resolutionHeight == resHeight,
                    enabled = isChannelOpen,
                    onClick = { onResolutionSelected(resHeight) },
                    label = { Text("${resHeight}p") },
                )
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = stringResource(R.string.remote_fps_label),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.width(76.dp),
            )
            for (fps in FPS_OPTIONS) {
                FilterChip(
                    selected = status.fps == fps,
                    enabled = isChannelOpen,
                    onClick = { onFpsSelected(fps) },
                    label = { Text("$fps") },
                )
            }
        }
    }
}
