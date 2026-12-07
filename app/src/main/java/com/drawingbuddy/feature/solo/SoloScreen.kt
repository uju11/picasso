package com.drawingbuddy.feature.solo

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
import androidx.compose.foundation.background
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.drawingbuddy.R
import com.drawingbuddy.ui.components.DisplayRotationObserver
import com.drawingbuddy.ui.components.MediaNoticeBanner
import com.drawingbuddy.ui.components.SaveSessionDialog
import com.drawingbuddy.ui.components.TimeLapseRecordingPill
import com.drawingbuddy.ui.components.rememberImagePickerLauncher
import com.drawingbuddy.ui.overlay.GridOverlay
import com.drawingbuddy.ui.overlay.OverlayImageLayer
import com.drawingbuddy.ui.overlay.ScreenLockOverlay
import kotlinx.coroutines.delay

@Composable
fun SoloScreen(
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: SoloViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val surfaceRequest by viewModel.surfaceRequest.collectAsStateWithLifecycle()
    val overlayController = viewModel.overlayController
    val overlayState = uiState.overlay

    val hasCameraFeature = remember(context) {
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
    }
    var hasRequestedPermission by rememberSaveable { mutableStateOf(false) }
    var permissionDeniedOnce by rememberSaveable { mutableStateOf(false) }
    var showSaveSessionDialog by rememberSaveable { mutableStateOf(false) }
    var pendingStorageAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var localStorageWarning by remember { mutableStateOf<String?>(null) }

    val activity = remember(context) { context.findActivity() }
    DisposableEffect(activity) {
        val window = activity?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        viewModel.onCameraPermissionResult(granted)
        if (!granted) {
            permissionDeniedOnce = true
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

    val launchImagePicker = rememberImagePickerLauncher(
        onImageSelected = viewModel::onImageSelected,
        onPickerUnavailable = {
            localStorageWarning = context.getString(R.string.picker_unavailable)
        },
    )

    DisplayRotationObserver(
        enabled = hasCameraFeature && uiState.hasCameraPermission,
        onRotationChanged = viewModel::updateTargetRotation,
    )

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        val granted = context.checkSelfPermission(Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        viewModel.onCameraPermissionResult(granted)
    }

    LaunchedEffect(Unit) {
        if (!hasCameraFeature) return@LaunchedEffect
        val granted = context.checkSelfPermission(Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        viewModel.onCameraPermissionResult(granted)
        if (!granted && !hasRequestedPermission) {
            hasRequestedPermission = true
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    LaunchedEffect(uiState.hasCameraPermission, lifecycleOwner) {
        if (hasCameraFeature && uiState.hasCameraPermission) {
            viewModel.bindToCamera(context, lifecycleOwner)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        if (!hasCameraFeature) {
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
        } else if (!uiState.hasCameraPermission) {
            CameraPermissionContent(
                permissionDeniedOnce = permissionDeniedOnce,
                onRequestPermission = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                onOpenSettings = { context.openAppSettings() },
                onNavigateBack = onNavigateBack,
            )
        } else {
            surfaceRequest?.let { request ->
                CameraXViewfinder(
                    surfaceRequest = request,
                    implementationMode = ImplementationMode.EMBEDDED,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            OverlayImageLayer(
                state = overlayState,
                gesturesEnabled = !uiState.isScreenLocked,
                onViewportSizeChanged = overlayController::onViewportSizeChanged,
                onTransformGesture = overlayController::onTransformGesture,
            )

            GridOverlay(
                grid = overlayState.grid,
                surface = overlayState.surface,
            )

            uiState.cameraError?.let { errorMsg ->
                StatusBanner(
                    message = errorMsg,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp),
                )
            }

            if (overlayState.imageMeta == null && uiState.cameraError == null && !overlayState.isImportingImage) {
                Surface(
                    onClick = launchImagePicker,
                    color = Color(0xB30E0F12),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp),
                ) {
                    Text(
                        text = stringResource(R.string.import_prompt),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                    )
                }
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

            if (uiState.timeLapse.isRecording || uiState.timeLapse.isSaving) {
                TimeLapseRecordingPill(
                    state = uiState.timeLapse,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .statusBarsPadding()
                        .padding(top = 64.dp, start = 14.dp),
                )
            }

            (localStorageWarning ?: uiState.statusMessage)?.let { notice ->
                MediaNoticeBanner(
                    message = notice,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(top = 104.dp),
                )
            }

            if (uiState.isScreenLocked) {
                ScreenLockOverlay(
                    onUnlock = { viewModel.onSetScreenLocked(false) },
                )
            } else {
                SoloTopBar(
                    hasImage = overlayState.imageMeta != null,
                    isOverlayVisible = overlayState.isOverlayVisible,
                    isOverlayLocked = overlayState.isOverlayLocked,
                    hasFlashUnit = uiState.hasFlashUnit,
                    isFlashlightOn = uiState.isFlashlightOn,
                    isSavingSnapshot = uiState.isSavingSnapshot,
                    isTimeLapseRecording = uiState.timeLapse.isRecording,
                    isTimeLapseSaving = uiState.timeLapse.isSaving,
                    onNavigateBack = onNavigateBack,
                    onImportClick = launchImagePicker,
                    onToggleVisibility = overlayController::onToggleVisibility,
                    onToggleLock = overlayController::onToggleLock,
                    onToggleFlashlight = viewModel::onToggleFlashlight,
                    onSnapshotClick = { runWithStoragePermission { viewModel.onSaveSnapshot() } },
                    onToggleTimeLapse = { runWithStoragePermission { viewModel.onToggleTimeLapse() } },
                    onSaveSessionClick = { showSaveSessionDialog = true },
                    onEnableScreenLock = { viewModel.onSetScreenLocked(true) },
                    modifier = Modifier.align(Alignment.TopCenter),
                )

                SoloControlDock(
                    uiState = uiState,
                    overlayController = overlayController,
                    onSelectTab = viewModel::onSelectTab,
                    onToggleExpanded = viewModel::onTogglePanelExpanded,
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }

            if (showSaveSessionDialog) {
                SaveSessionDialog(
                    initialName = viewModel.defaultSessionName(),
                    onDismiss = { showSaveSessionDialog = false },
                    onConfirm = { sessionName ->
                        showSaveSessionDialog = false
                        viewModel.onSaveSession(sessionName)
                    },
                )
            }
        }
    }
}

@Composable
private fun CameraPermissionContent(
    permissionDeniedOnce: Boolean,
    onRequestPermission: () -> Unit,
    onOpenSettings: () -> Unit,
    onNavigateBack: () -> Unit,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val showRationale = activity?.shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) == true
    val permanentlyDenied = permissionDeniedOnce && !showRationale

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
            modifier = Modifier.align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(R.string.camera_permission_title),
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onBackground,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.camera_permission_message),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(24.dp))
            Button(
                onClick = if (permanentlyDenied) onOpenSettings else onRequestPermission,
            ) {
                Text(
                    text = stringResource(
                        if (permanentlyDenied) R.string.open_settings else R.string.grant_camera_permission,
                    ),
                )
            }
        }
    }
}

@Composable
private fun StatusBanner(
    message: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = Color(0xCC17191E),
        shape = RoundedCornerShape(16.dp),
        modifier = modifier,
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
        )
    }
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
