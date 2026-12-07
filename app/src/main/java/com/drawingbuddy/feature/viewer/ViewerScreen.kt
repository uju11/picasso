package com.drawingbuddy.feature.viewer

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.compose.CameraXViewfinder
import androidx.camera.viewfinder.core.ImplementationMode
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.drawingbuddy.R
import com.drawingbuddy.core.network.StreamLinkState
import com.drawingbuddy.core.overlay.OverlayTransform
import com.drawingbuddy.core.overlay.computeFittedBoxSize
import com.drawingbuddy.ui.components.MediaNoticeBanner
import com.drawingbuddy.ui.components.SaveSessionDialog
import com.drawingbuddy.ui.components.StreamMinimap
import com.drawingbuddy.ui.components.StreamStatusPill
import com.drawingbuddy.ui.components.StreamSurfaceHandle
import com.drawingbuddy.ui.components.TimeLapseRecordingPill
import com.drawingbuddy.ui.components.WebRtcVideoSurface
import com.drawingbuddy.ui.overlay.GridOverlay
import com.drawingbuddy.ui.overlay.OverlayImageLayer
import com.drawingbuddy.ui.overlay.ScreenLockOverlay
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.delay
import org.webrtc.EglBase

@Composable
fun ViewerScreen(
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: ViewerViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val scannerSurfaceRequest by viewModel.scannerSurfaceRequest.collectAsStateWithLifecycle()
    val overlayController = viewModel.overlayController
    val overlayState = uiState.overlay

    val hasCameraFeature = remember(context) {
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
    }
    var hasRequestedPermission by rememberSaveable { mutableStateOf(false) }
    var permissionDeniedOnce by rememberSaveable { mutableStateOf(false) }
    var localNetDeniedOnce by rememberSaveable { mutableStateOf(false) }
    var showSaveSessionDialog by rememberSaveable { mutableStateOf(false) }
    var pendingStorageAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var localStorageWarning by remember { mutableStateOf<String?>(null) }
    val streamSurfaceHandle = remember { StreamSurfaceHandle() }

    val activity = remember(context) { context.findActivity() }
    DisposableEffect(activity) {
        val window = activity?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        val hasCamera = context.hasViewerCameraPermission()
        val hasLocalNet = context.hasViewerLocalNetworkPermission()
        viewModel.onPermissionsUpdated(hasCamera, hasLocalNet)
        if (!hasCamera || !hasLocalNet) {
            permissionDeniedOnce = true
        }
        if (!hasLocalNet) {
            localNetDeniedOnce = true
        }
    }

    val storagePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val action = pendingStorageAction
        pendingStorageAction = null
        if (granted) {
            action?.invoke()
        } else {
            localStorageWarning = context.getString(R.string.storage_permission_required)
        }
    }

    val runWithStoragePermission: (() -> Unit) -> Unit = { action ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
            context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        ) {
            action()
        } else {
            pendingStorageAction = action
            storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    val launchImagePicker = com.drawingbuddy.ui.components.rememberImagePickerLauncher(
        onImageSelected = viewModel::onImageSelected,
        onPickerUnavailable = {
            localStorageWarning = context.getString(R.string.picker_unavailable)
        },
    )

    com.drawingbuddy.ui.components.DisplayRotationObserver(
        enabled = hasCameraFeature && uiState.hasCameraPermission && uiState.hasLocalNetworkPermission && uiState.isScanning,
        onRotationChanged = viewModel::updateScannerTargetRotation,
    )

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.onPermissionsUpdated(
            hasCamera = context.hasViewerCameraPermission(),
            hasLocalNetwork = context.hasViewerLocalNetworkPermission(),
        )
    }

    LaunchedEffect(Unit) {
        if (!hasCameraFeature) return@LaunchedEffect
        val hasCamera = context.hasViewerCameraPermission()
        val hasLocalNet = context.hasViewerLocalNetworkPermission()
        viewModel.onPermissionsUpdated(hasCamera, hasLocalNet)
        val missing = missingViewerPermissions(context)
        if (missing.isNotEmpty() && !hasRequestedPermission) {
            hasRequestedPermission = true
            permissionLauncher.launch(missing)
        }
    }

    LaunchedEffect(uiState.hasCameraPermission, uiState.hasLocalNetworkPermission, uiState.isScanning, lifecycleOwner) {
        if (hasCameraFeature && uiState.hasCameraPermission && uiState.hasLocalNetworkPermission && uiState.isScanning) {
            viewModel.bindScannerCamera(context, lifecycleOwner)
        } else {
            viewModel.unbindScannerCamera()
        }
    }

    LaunchedEffect(uiState.statusMessage) {
        if (uiState.statusMessage != null) {
            delay(2500L)
            viewModel.dismissStatusMessage()
        }
    }

    LaunchedEffect(localStorageWarning) {
        if (localStorageWarning != null) {
            delay(3000L)
            localStorageWarning = null
        }
    }

    val overlayManipulable = overlayState.imageMeta != null &&
        !overlayState.isOverlayLocked &&
        overlayState.isOverlayVisible
    val effectiveGestureTarget = if (overlayManipulable && uiState.gestureTarget == ViewerGestureTarget.OVERLAY) {
        ViewerGestureTarget.OVERLAY
    } else {
        ViewerGestureTarget.STREAM
    }

    val showMinimap = !uiState.isScanning &&
        uiState.remoteVideoTrack != null &&
        (uiState.streamTransform.scale > 1.05f ||
            uiState.streamTransform.offsetX != 0f ||
            uiState.streamTransform.offsetY != 0f)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        if (uiState.isScanning && !hasCameraFeature) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(24.dp),
            ) {
                IconButton(
                    onClick = onNavigateBack,
                    modifier = Modifier.align(Alignment.TopStart),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_arrow_back),
                        contentDescription = stringResource(R.string.back),
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
                Text(
                    text = stringResource(R.string.camera_unavailable),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.align(Alignment.Center),
                )
            }
        } else if (uiState.isScanning && (!uiState.hasCameraPermission || !uiState.hasLocalNetworkPermission)) {
            ViewerPermissionView(
                permissionDeniedOnce = permissionDeniedOnce,
                onRequestPermission = {
                    val missing = missingViewerPermissions(context)
                    if (missing.isNotEmpty()) {
                        permissionLauncher.launch(missing)
                    }
                },
                onOpenSettings = { context.openAppSettings() },
                onNavigateBack = onNavigateBack,
            )
        } else {
            if (uiState.isScanning) {
                scannerSurfaceRequest?.let { request ->
                    CameraXViewfinder(
                        surfaceRequest = request,
                        implementationMode = ImplementationMode.EMBEDDED,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                ScannerReticleOverlay(
                    modifier = Modifier.align(Alignment.Center),
                )

                ViewerTopBar(
                    linkState = uiState.linkState,
                    latencyMs = uiState.latencyMs,
                    isScanning = true,
                    hasOverlayImage = false,
                    isOverlayVisible = true,
                    isOverlayLocked = false,
                    isFrozen = false,
                    isCalibrated = false,
                    isCalibrating = false,
                    onNavigateBack = onNavigateBack,
                    onImportClick = {},
                    onToggleOverlayVisibility = {},
                    onToggleOverlayLock = {},
                    onToggleFreeze = {},
                    onToggleCalibrate = {},
                    onEnableScreenLock = {},
                    onRescan = viewModel::rescan,
                    modifier = Modifier.align(Alignment.TopCenter),
                )
            } else {
                val isCalibrating = uiState.calibration.isEditing
                val isCalibratedActive = uiState.calibration.isCalibrated && !isCalibrating
                val targetContentW = if (isCalibratedActive && overlayState.surface.matchSurfaceAspect && overlayState.surface.isValid) {
                    overlayState.surface.width.roundToInt().coerceAtLeast(10)
                } else {
                    uiState.streamWidth
                }
                val targetContentH = if (isCalibratedActive && overlayState.surface.matchSurfaceAspect && overlayState.surface.isValid) {
                    overlayState.surface.height.roundToInt().coerceAtLeast(10)
                } else {
                    uiState.streamHeight
                }

                StreamViewportLayer(
                    uiState = uiState,
                    eglBaseContext = viewModel.eglBaseContext,
                    streamSurfaceHandle = streamSurfaceHandle,
                    viewportSize = overlayState.viewportSize,
                    isCalibratedActive = isCalibratedActive,
                    targetContentW = targetContentW,
                    targetContentH = targetContentH,
                    effectiveGestureTarget = effectiveGestureTarget,
                    gesturesEnabled = !uiState.isScreenLocked && !isCalibrating,
                    collectMinimapThumbnails = showMinimap && !isCalibrating,
                    onViewportSizeChanged = overlayController::onViewportSizeChanged,
                    onStreamTransformGesture = viewModel::onStreamTransformGesture,
                    onOverlayTransformGesture = overlayController::onTransformGesture,
                    onCalibrationCornerMoved = viewModel::onCalibrationCornerMoved,
                    onDoubleTapReset = viewModel::onResetStreamTransform,
                    onFrameSizeChanged = viewModel::onStreamFrameSizeChanged,
                    onFreezeFrameCaptured = viewModel::onFreezeFrameCaptured,
                    onThumbnailCaptured = viewModel::onMinimapThumbnailCaptured,
                )

                if (!isCalibratedActive && !isCalibrating) {
                    OverlayImageLayer(
                        state = overlayState,
                        gesturesEnabled = !uiState.isScreenLocked && effectiveGestureTarget == ViewerGestureTarget.OVERLAY,
                        onViewportSizeChanged = overlayController::onViewportSizeChanged,
                        onTransformGesture = overlayController::onTransformGesture,
                    )

                    GridOverlay(
                        grid = overlayState.grid,
                        surface = overlayState.surface,
                    )
                }

                val showConnectionOverlay = uiState.linkState != StreamLinkState.Live &&
                    !uiState.isFrozen &&
                    uiState.remoteVideoTrack == null
                if (showConnectionOverlay) {
                    val showLocalNetRationale = Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN &&
                        activity?.shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_LOCAL_NETWORK) == true
                    val localNetPermanentlyDenied = localNetDeniedOnce &&
                        !context.hasViewerLocalNetworkPermission() &&
                        !showLocalNetRationale

                    ConnectionOverlayCard(
                        linkState = uiState.linkState,
                        detail = uiState.statusDetail,
                        errorMessage = uiState.errorMessage,
                        needsLocalNetworkPermission = uiState.needsLocalNetworkPermission,
                        localNetworkPermanentlyDenied = localNetPermanentlyDenied,
                        canRetryNow = uiState.pairedPayload != null && !uiState.needsLocalNetworkPermission,
                        onAllowLocalNetwork = {
                            if (localNetPermanentlyDenied) {
                                context.openAppSettings()
                            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
                                permissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_LOCAL_NETWORK))
                            }
                        },
                        onRetryNow = viewModel::onReconnectNow,
                        onRescan = viewModel::rescan,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(24.dp),
                    )
                }

                if (showMinimap && !uiState.isScreenLocked && !isCalibrating) {
                    StreamMinimap(
                        thumbnail = if (uiState.isFrozen) {
                            if (isCalibratedActive) {
                                uiState.calibration.warpedFrozenBitmap ?: uiState.frozenBitmap
                            } else {
                                uiState.frozenBitmap
                            }
                        } else {
                            uiState.minimapThumbnail
                        },
                        streamWidth = targetContentW,
                        streamHeight = targetContentH,
                        viewportSize = overlayState.viewportSize,
                        streamTransform = uiState.streamTransform,
                        onResetClick = viewModel::onResetStreamTransform,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .statusBarsPadding()
                            .padding(top = 112.dp, end = 12.dp),
                    )
                }

                if (uiState.isFrozen ||
                    isCalibratedActive ||
                    uiState.isLoadingDetail ||
                    uiState.detailSlice != null ||
                    uiState.timeLapse.isRecording ||
                    uiState.timeLapse.isSaving
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .statusBarsPadding()
                            .padding(top = 112.dp, start = 12.dp),
                    ) {
                        TimeLapseRecordingPill(state = uiState.timeLapse)
                        if (uiState.isFrozen) {
                            Surface(
                                color = Color(0xCC0E0F12),
                                shape = RoundedCornerShape(14.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.frozen_badge),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                )
                            }
                        }
                        if (isCalibratedActive) {
                            Surface(
                                color = Color(0xCC0E0F12),
                                shape = RoundedCornerShape(14.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.calibration_active_badge),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = Color(0xFF69F0AE),
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                )
                            }
                        }
                        if (uiState.isLoadingDetail) {
                            Surface(
                                color = Color(0xCC0E0F12),
                                shape = RoundedCornerShape(14.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.detail_loading_badge),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = Color(0xFFFFD54F),
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                )
                            }
                        } else if (uiState.detailSlice != null) {
                            Surface(
                                color = Color(0xCC0E0F12),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.clickable(onClick = viewModel::onDismissDetail),
                            ) {
                                Text(
                                    text = "${stringResource(R.string.detail_badge)} ✕",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = Color(0xFF8AB4F8),
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                )
                            }
                        }
                    }
                }

                (localStorageWarning ?: uiState.statusMessage)?.let { notice ->
                    MediaNoticeBanner(
                        message = notice,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .statusBarsPadding()
                            .padding(top = 152.dp),
                    )
                }

                if (overlayState.isImportingImage || overlayState.isProcessingFilters) {
                    Surface(
                        color = Color(0xCC0E0F12),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .statusBarsPadding()
                            .padding(top = 64.dp, end = 16.dp),
                    ) {
                        CircularProgressIndicator(
                            strokeWidth = 2.5.dp,
                            modifier = Modifier
                                .padding(10.dp)
                                .size(20.dp),
                        )
                    }
                }

                overlayState.importError?.let { errorMsg ->
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(24.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        ) {
                            Text(
                                text = errorMsg,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            TextButton(onClick = overlayController::dismissImportError) {
                                Text("OK")
                            }
                        }
                    }
                }

                if (uiState.isScreenLocked) {
                    ScreenLockOverlay(
                        onUnlock = { viewModel.onSetScreenLocked(false) },
                    )
                } else {
                    ViewerTopBar(
                        linkState = uiState.linkState,
                        latencyMs = uiState.latencyMs,
                        isScanning = false,
                        hasOverlayImage = overlayState.imageMeta != null,
                        isOverlayVisible = overlayState.isOverlayVisible,
                        isOverlayLocked = overlayState.isOverlayLocked,
                        isFrozen = uiState.isFrozen,
                        isCalibrated = uiState.calibration.isCalibrated,
                        isCalibrating = isCalibrating,
                        isDataChannelOpen = uiState.isDataChannelOpen,
                        isLoadingDetail = uiState.isLoadingDetail,
                        isSavingSnapshot = uiState.isSavingSnapshot,
                        isTimeLapseRecording = uiState.timeLapse.isRecording,
                        isTimeLapseSaving = uiState.timeLapse.isSaving,
                        onNavigateBack = onNavigateBack,
                        onImportClick = launchImagePicker,
                        onToggleOverlayVisibility = overlayController::onToggleVisibility,
                        onToggleOverlayLock = overlayController::onToggleLock,
                        onToggleFreeze = viewModel::onToggleFreeze,
                        onToggleCalibrate = viewModel::onEnterCalibration,
                        onRefreshDetail = viewModel::onRequestDetailNow,
                        onSnapshotClick = {
                            runWithStoragePermission {
                                viewModel.onSaveSnapshot { streamSurfaceHandle.captureBitmap() }
                            }
                        },
                        onToggleTimeLapse = {
                            runWithStoragePermission {
                                viewModel.onToggleTimeLapse { streamSurfaceHandle.captureBitmap() }
                            }
                        },
                        onSaveSessionClick = { showSaveSessionDialog = true },
                        onEnableScreenLock = { viewModel.onSetScreenLocked(true) },
                        onRescan = viewModel::rescan,
                        modifier = Modifier.align(Alignment.TopCenter),
                    )

                    if (isCalibrating) {
                        CalibrationControlBar(
                            hasFrozenFrame = uiState.frozenBitmap != null,
                            isQuadValid = uiState.calibration.isEditQuadValid,
                            onApply = viewModel::onApplyCalibration,
                            onCancel = viewModel::onCancelCalibration,
                            onReset = viewModel::onResetCalibration,
                            modifier = Modifier.align(Alignment.BottomCenter),
                        )
                    } else if (!showConnectionOverlay) {
                        ViewerControlDock(
                            uiState = uiState,
                            effectiveGestureTarget = effectiveGestureTarget,
                            overlayController = overlayController,
                            onSelectTab = viewModel::onSelectTab,
                            onToggleExpanded = viewModel::onTogglePanelExpanded,
                            onSelectGestureTarget = viewModel::onSelectGestureTarget,
                            onToggleFreeze = viewModel::onToggleFreeze,
                            onRotateStream90 = viewModel::onRotateStream90,
                            onToggleStreamFlip = viewModel::onToggleStreamFlip,
                            onResetStreamTransform = viewModel::onResetStreamTransform,
                            onEnterCalibration = viewModel::onEnterCalibration,
                            onResetCalibration = viewModel::onResetCalibration,
                            onRefreshDetail = viewModel::onRequestDetailNow,
                            onDismissDetail = viewModel::onDismissDetail,
                            onRemoteZoomChanged = viewModel::onRemoteZoomChanged,
                            onRemoteToggleFocusLock = viewModel::onRemoteToggleFocusLock,
                            onRemoteToggleExposureLock = viewModel::onRemoteToggleExposureLock,
                            onRemoteToggleTorch = viewModel::onRemoteToggleTorch,
                            onRemoteResolutionSelected = viewModel::onRemoteResolutionSelected,
                            onRemoteFpsSelected = viewModel::onRemoteFpsSelected,
                            modifier = Modifier.align(Alignment.BottomCenter),
                        )
                    }
                }
            }

            if (showSaveSessionDialog) {
                SaveSessionDialog(
                    initialName = viewModel.defaultSessionName(),
                    onDismiss = { showSaveSessionDialog = false },
                    onConfirm = { sessionName ->
                        showSaveSessionDialog = false
                        viewModel.onSaveSession(
                            name = sessionName,
                            previewBitmap = streamSurfaceHandle.captureBitmap(),
                        )
                    },
                )
            }
        }
    }
}

@Composable
private fun StreamViewportLayer(
    uiState: ViewerUiState,
    eglBaseContext: EglBase.Context,
    streamSurfaceHandle: StreamSurfaceHandle,
    viewportSize: IntSize,
    isCalibratedActive: Boolean,
    targetContentW: Int,
    targetContentH: Int,
    effectiveGestureTarget: ViewerGestureTarget,
    gesturesEnabled: Boolean,
    collectMinimapThumbnails: Boolean,
    onViewportSizeChanged: (IntSize) -> Unit,
    onStreamTransformGesture: (Offset, Offset, Float, Float) -> Unit,
    onOverlayTransformGesture: (Offset, Offset, Float, Float) -> Unit,
    onCalibrationCornerMoved: (Int, Offset) -> Unit,
    onDoubleTapReset: () -> Unit,
    onFrameSizeChanged: (Int, Int) -> Unit,
    onFreezeFrameCaptured: (android.graphics.Bitmap) -> Unit,
    onThumbnailCaptured: (android.graphics.Bitmap) -> Unit,
) {
    val handleStreamGestures = gesturesEnabled && effectiveGestureTarget == ViewerGestureTarget.STREAM
    val handleCalibratedOverlayGestures = gesturesEnabled &&
        isCalibratedActive &&
        effectiveGestureTarget == ViewerGestureTarget.OVERLAY
    val currentStreamTransform = uiState.streamTransform

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged(onViewportSizeChanged)
            .pointerInput(handleStreamGestures) {
                if (!handleStreamGestures) return@pointerInput
                detectTapGestures(
                    onDoubleTap = { onDoubleTapReset() },
                )
            }
            .pointerInput(
                handleStreamGestures,
                handleCalibratedOverlayGestures,
                viewportSize,
                currentStreamTransform,
            ) {
                if (!handleStreamGestures && !handleCalibratedOverlayGestures) return@pointerInput
                val center = Offset(viewportSize.width / 2f, viewportSize.height / 2f)
                detectTransformGestures { centroid, pan, zoom, rotation ->
                    if (handleStreamGestures) {
                        onStreamTransformGesture(
                            centroid - center,
                            pan,
                            zoom,
                            rotation,
                        )
                    } else if (handleCalibratedOverlayGestures) {
                        val (localCentroid, localPan, localRot) = inverseMapScreenGesture(
                            centroidFromCenter = centroid - center,
                            pan = pan,
                            rotationDegrees = rotation,
                            streamTransform = currentStreamTransform,
                        )
                        onOverlayTransformGesture(localCentroid, localPan, zoom, localRot)
                    }
                }
            },
    ) {
        val track = uiState.remoteVideoTrack
        val rawFrozenBmp = uiState.frozenBitmap
        val displayFrozenBmp = if (isCalibratedActive) {
            uiState.calibration.warpedFrozenBitmap ?: rawFrozenBmp
        } else {
            rawFrozenBmp
        }
        if ((track != null || (uiState.isFrozen && displayFrozenBmp != null)) &&
            viewportSize.width > 0 &&
            viewportSize.height > 0
        ) {
            val baseSize = computeFittedBoxSize(
                contentWidth = targetContentW,
                contentHeight = targetContentH,
                viewport = viewportSize,
                fillFraction = 1f,
            )
            val density = LocalDensity.current
            val baseW = with(density) { baseSize.width.toDp() }
            val baseH = with(density) { baseSize.height.toDp() }
            val t = if (uiState.calibration.isEditing) OverlayTransform() else uiState.streamTransform

            Box(
                modifier = Modifier
                    .size(baseW, baseH)
                    .graphicsLayer {
                        translationX = t.offsetX
                        translationY = t.offsetY
                        scaleX = t.scale * (if (t.isFlippedHorizontal) -1f else 1f)
                        scaleY = t.scale
                        rotationZ = t.rotationDegrees
                    }
                    .then(if (isCalibratedActive) Modifier.clipToBounds() else Modifier),
            ) {
                if (track != null) {
                    WebRtcVideoSurface(
                        videoTrack = track,
                        eglBaseContext = eglBaseContext,
                        handle = streamSurfaceHandle,
                        isFrozen = uiState.isFrozen,
                        collectThumbnails = collectMinimapThumbnails,
                        inverseHomographyRowMajor = if (isCalibratedActive) {
                            uiState.calibration.inverseHomographyRowMajor
                        } else {
                            null
                        },
                        onFrameSizeChanged = onFrameSizeChanged,
                        onFreezeFrameCaptured = onFreezeFrameCaptured,
                        onThumbnailCaptured = onThumbnailCaptured,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                if (uiState.isFrozen && displayFrozenBmp != null) {
                    val frozenImage = remember(displayFrozenBmp) { displayFrozenBmp.asImageBitmap() }
                    Image(
                        bitmap = frozenImage,
                        contentDescription = null,
                        contentScale = ContentScale.FillBounds,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                val detailSlice = uiState.detailSlice
                if (!uiState.calibration.isEditing && detailSlice != null) {
                    val detailImage = remember(detailSlice.bitmap) { detailSlice.bitmap.asImageBitmap() }
                    Canvas(modifier = Modifier.fillMaxSize()) {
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
                if (uiState.calibration.isEditing) {
                    CalibrationQuadOverlay(
                        corners = uiState.calibration.editCorners,
                        isQuadValid = uiState.calibration.isEditQuadValid,
                        onCornerMoved = onCalibrationCornerMoved,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else if (isCalibratedActive) {
                    val overlayState = uiState.overlay
                    OverlayImageLayer(
                        state = overlayState,
                        gesturesEnabled = false,
                        onViewportSizeChanged = onViewportSizeChanged,
                        onTransformGesture = { _, _, _, _ -> },
                        containerSizeOverride = IntSize(
                            width = baseSize.width.roundToInt().coerceAtLeast(1),
                            height = baseSize.height.roundToInt().coerceAtLeast(1),
                        ),
                        fitFillFraction = 1f,
                        modifier = Modifier.fillMaxSize(),
                    )
                    GridOverlay(
                        grid = overlayState.grid,
                        surface = overlayState.surface,
                        fitSurfaceAspect = false,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }
}

private fun inverseMapScreenGesture(
    centroidFromCenter: Offset,
    pan: Offset,
    rotationDegrees: Float,
    streamTransform: OverlayTransform,
): Triple<Offset, Offset, Float> {
    val safeScale = streamTransform.scale.coerceAtLeast(0.01f)
    val rad = Math.toRadians(-streamTransform.rotationDegrees.toDouble())
    val cosInv = cos(rad).toFloat()
    val sinInv = sin(rad).toFloat()
    val flipSign = if (streamTransform.isFlippedHorizontal) -1f else 1f

    val dx = centroidFromCenter.x - streamTransform.offsetX
    val dy = centroidFromCenter.y - streamTransform.offsetY
    val rx = dx * cosInv - dy * sinInv
    val ry = dx * sinInv + dy * cosInv
    val localCentroid = Offset((rx / safeScale) * flipSign, ry / safeScale)

    val prx = pan.x * cosInv - pan.y * sinInv
    val pry = pan.x * sinInv + pan.y * cosInv
    val localPan = Offset((prx / safeScale) * flipSign, pry / safeScale)

    val localRotation = if (streamTransform.isFlippedHorizontal) -rotationDegrees else rotationDegrees
    return Triple(localCentroid, localPan, localRotation)
}

@Composable
private fun ScannerReticleOverlay(modifier: Modifier = Modifier) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier.padding(24.dp),
    ) {
        Box(
            modifier = Modifier
                .size(230.dp)
                .border(
                    width = 2.dp,
                    color = MaterialTheme.colorScheme.primary,
                    shape = RoundedCornerShape(20.dp),
                ),
        )
        Spacer(modifier = Modifier.height(16.dp))
        Surface(
            color = Color(0xCC0E0F12),
            shape = RoundedCornerShape(12.dp),
        ) {
            Text(
                text = stringResource(R.string.viewer_scan_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun ConnectionOverlayCard(
    linkState: StreamLinkState,
    detail: String?,
    errorMessage: String?,
    needsLocalNetworkPermission: Boolean,
    localNetworkPermanentlyDenied: Boolean,
    canRetryNow: Boolean,
    onAllowLocalNetwork: () -> Unit,
    onRetryNow: () -> Unit,
    onRescan: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = Color(0xCC121418),
        shape = RoundedCornerShape(20.dp),
        modifier = modifier,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 20.dp),
        ) {
            if (!needsLocalNetworkPermission) {
                CircularProgressIndicator(modifier = Modifier.size(32.dp))
            }
            StreamStatusPill(linkState = linkState)
            detail?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                    textAlign = TextAlign.Center,
                )
            }
            errorMessage?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                )
            }
            if (needsLocalNetworkPermission) {
                Button(onClick = onAllowLocalNetwork) {
                    Text(
                        text = stringResource(
                            if (localNetworkPermanentlyDenied) {
                                R.string.open_settings
                            } else {
                                R.string.viewer_allow_local_network
                            },
                        ),
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (canRetryNow) {
                    Button(onClick = onRetryNow) {
                        Text(text = stringResource(R.string.viewer_reconnect_now))
                    }
                }
                FilledTonalButton(onClick = onRescan) {
                    Text(text = stringResource(R.string.viewer_rescan))
                }
            }
        }
    }
}

@Composable
private fun ViewerPermissionView(
    permissionDeniedOnce: Boolean,
    onRequestPermission: () -> Unit,
    onOpenSettings: () -> Unit,
    onNavigateBack: () -> Unit,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val missingPerms = missingViewerPermissions(context)
    val showRationale = activity != null && missingPerms.any { perm ->
        activity.shouldShowRequestPermissionRationale(perm)
    }
    val permanentlyDenied = permissionDeniedOnce && missingPerms.isNotEmpty() && !showRationale

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(24.dp),
    ) {
        IconButton(
            onClick = onNavigateBack,
            modifier = Modifier.align(Alignment.TopStart),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_arrow_back),
                contentDescription = stringResource(R.string.back),
                tint = MaterialTheme.colorScheme.onBackground,
            )
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.align(Alignment.Center),
        ) {
            Text(
                text = stringResource(R.string.viewer_permission_title),
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onBackground,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.viewer_permission_message),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(24.dp))
            Button(onClick = if (permanentlyDenied) onOpenSettings else onRequestPermission) {
                Text(
                    text = stringResource(
                        if (permanentlyDenied) R.string.open_settings else R.string.viewer_allow_permissions,
                    ),
                )
            }
        }
    }
}

private fun Context.hasViewerCameraPermission(): Boolean =
    checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

private fun Context.hasViewerLocalNetworkPermission(): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN ||
        checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

private fun missingViewerPermissions(context: Context): Array<String> {
    val missing = mutableListOf<String>()
    if (!context.hasViewerCameraPermission()) {
        missing += Manifest.permission.CAMERA
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN &&
        !context.hasViewerLocalNetworkPermission()
    ) {
        missing += Manifest.permission.ACCESS_LOCAL_NETWORK
    }
    return missing.toTypedArray()
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private fun Context.openAppSettings() {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", packageName, null),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    startActivity(intent)
}
