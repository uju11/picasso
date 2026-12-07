package com.drawingbuddy.feature.eye

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.drawingbuddy.R
import com.drawingbuddy.core.network.PairingPayload
import com.drawingbuddy.core.network.StreamLinkState
import com.drawingbuddy.ui.components.StreamStatusPill
import com.drawingbuddy.ui.components.WebRtcVideoSurface

@Composable
fun EyeScreen(
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: EyeViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val state by viewModel.state.collectAsStateWithLifecycle()

    val hasCameraFeature = remember(context) {
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
    }
    var hasPermissions by remember { mutableStateOf(context.hasEyeRequiredPermissions()) }
    var permissionDeniedOnce by rememberSaveable { mutableStateOf(false) }
    var locationDeniedOnce by rememberSaveable { mutableStateOf(false) }
    var autoPromptedFallbackLocation by rememberSaveable { mutableStateOf(false) }
    var pendingRestartAfterAction by rememberSaveable { mutableStateOf(false) }
    var hasAutoStarted by rememberSaveable { mutableStateOf(false) }
    var showQrOverlay by rememberSaveable { mutableStateOf(true) }

    val activity = remember(context) { findActivity(context) }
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
        hasPermissions = context.hasEyeRequiredPermissions()
        if (!hasPermissions) {
            permissionDeniedOnce = true
        } else if (!state.isServiceRunning) {
            hasAutoStarted = true
            viewModel.startEye(context)
        }
    }

    val fallbackLocationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        val fineGranted = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (fineGranted) {
            locationDeniedOnce = false
            pendingRestartAfterAction = false
            if (!state.isServiceRunning) {
                viewModel.startEye(context)
            }
        } else {
            locationDeniedOnce = true
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        val granted = context.hasEyeRequiredPermissions()
        hasPermissions = granted
        if (granted && hasCameraFeature && !state.isServiceRunning) {
            if (!hasAutoStarted || pendingRestartAfterAction) {
                hasAutoStarted = true
                pendingRestartAfterAction = false
                viewModel.startEye(context)
            }
        }
    }

    LaunchedEffect(Unit) {
        hasPermissions = context.hasEyeRequiredPermissions()
        if (!hasCameraFeature) return@LaunchedEffect
        if (!hasPermissions) {
            permissionLauncher.launch(eyePermissionsToRequest())
        } else if (!hasAutoStarted && !state.isServiceRunning) {
            hasAutoStarted = true
            viewModel.startEye(context)
        }
    }

    LaunchedEffect(state.needsLocationPermission) {
        if (state.needsLocationPermission && !autoPromptedFallbackLocation) {
            val fineGranted = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
            if (!fineGranted) {
                autoPromptedFallbackLocation = true
                fallbackLocationLauncher.launch(locationPermissionsToRequest())
            }
        }
    }

    LaunchedEffect(state.linkState) {
        if (state.linkState == StreamLinkState.Live) {
            showQrOverlay = false
        } else if (state.linkState == StreamLinkState.Searching) {
            showQrOverlay = true
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        if (!hasCameraFeature) {
            EyeCameraMissingView(onNavigateBack = onNavigateBack)
        } else if (!hasPermissions) {
            EyePermissionView(
                permissionDeniedOnce = permissionDeniedOnce,
                onRequestPermissions = { permissionLauncher.launch(eyePermissionsToRequest()) },
                onOpenSettings = { openAppSettings(context) },
                onOpenLocationSettings = { openLocationSettings(context) },
                onNavigateBack = onNavigateBack,
            )
        } else {
            state.localVideoTrack?.let { track ->
                WebRtcVideoSurface(
                    videoTrack = track,
                    eglBaseContext = viewModel.eglBaseContext,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            EyeTopBar(
                linkState = state.linkState,
                hasQr = state.qrBitmap != null,
                showQr = showQrOverlay,
                onToggleQr = { showQrOverlay = !showQrOverlay },
                onNavigateBack = {
                    viewModel.stopEye(context)
                    onNavigateBack()
                },
                modifier = Modifier.align(Alignment.TopCenter),
            )

            if (showQrOverlay || !state.isServiceRunning || state.errorMessage != null) {
                val fineLocationGranted = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED
                val showLocationRationale = activity?.shouldShowRequestPermissionRationale(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                ) ?: false
                val permanentlyDeniedLocation = locationDeniedOnce && !fineLocationGranted && !showLocationRationale

                EyePairingCard(
                    state = state,
                    fineLocationGranted = fineLocationGranted,
                    permanentlyDeniedLocation = permanentlyDeniedLocation,
                    onStart = { viewModel.startEye(context) },
                    onStop = { viewModel.stopEye(context) },
                    onRequestLocationPermission = {
                        pendingRestartAfterAction = true
                        fallbackLocationLauncher.launch(locationPermissionsToRequest())
                    },
                    onOpenAppSettings = {
                        pendingRestartAfterAction = true
                        openAppSettings(context)
                    },
                    onOpenLocationSettings = {
                        pendingRestartAfterAction = true
                        openLocationSettings(context)
                    },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(16.dp),
                )
            } else {
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    FilledTonalButton(onClick = { showQrOverlay = true }) {
                        Text(text = "Show QR")
                    }
                    Button(
                        onClick = { viewModel.stopEye(context) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                    ) {
                        Text(text = stringResource(R.string.eye_stop_stream))
                    }
                }
            }
        }
    }
}

@Composable
private fun EyeTopBar(
    linkState: StreamLinkState,
    hasQr: Boolean,
    showQr: Boolean,
    onToggleQr: () -> Unit,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(Color(0x990E0F12))
            .statusBarsPadding()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onNavigateBack) {
            Icon(
                painter = painterResource(R.drawable.ic_arrow_back),
                contentDescription = stringResource(R.string.back),
                tint = MaterialTheme.colorScheme.onBackground,
            )
        }
        Spacer(modifier = Modifier.width(4.dp))
        StreamStatusPill(linkState = linkState)
        Spacer(modifier = Modifier.weight(1f))
        if (hasQr) {
            FilledTonalButton(onClick = onToggleQr) {
                Text(text = if (showQr) "Hide QR" else "QR")
            }
        }
    }
}

@Composable
private fun EyePairingCard(
    state: EyeSessionState,
    fineLocationGranted: Boolean,
    permanentlyDeniedLocation: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRequestLocationPermission: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onOpenLocationSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = Color(0xE6121418),
        shape = RoundedCornerShape(20.dp),
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding(),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(20.dp),
        ) {
            state.statusDetail?.let { detail ->
                Text(
                    text = detail,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                    textAlign = TextAlign.Center,
                )
            }

            state.errorMessage?.let { err ->
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                )
                val showLocationControls = state.needsLocationPermission ||
                    err.contains("location", ignoreCase = true) ||
                    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
                if (showLocationControls) {
                    Spacer(modifier = Modifier.height(10.dp))
                    if (!fineLocationGranted) {
                        FilledTonalButton(
                            onClick = if (permanentlyDeniedLocation) {
                                onOpenAppSettings
                            } else {
                                onRequestLocationPermission
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = stringResource(
                                    if (permanentlyDeniedLocation) {
                                        R.string.open_settings
                                    } else {
                                        R.string.eye_allow_location
                                    },
                                ),
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                    FilledTonalButton(
                        onClick = onOpenLocationSettings,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(text = stringResource(R.string.eye_location_settings))
                    }
                }
            }

            val qrBmp = state.qrBitmap
            val payload = state.pairingPayload
            if (qrBmp != null && payload != null) {
                Spacer(modifier = Modifier.height(14.dp))
                Surface(
                    color = Color.White,
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Image(
                        bitmap = remember(qrBmp) { qrBmp.asImageBitmap() },
                        contentDescription = stringResource(R.string.eye_scan_qr_hint),
                        modifier = Modifier
                            .size(210.dp)
                            .padding(10.dp),
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))
                PairingCredentialsSummary(payload = payload)
            } else if (state.isServiceRunning) {
                Spacer(modifier = Modifier.height(16.dp))
                CircularProgressIndicator(modifier = Modifier.size(32.dp))
            }

            Spacer(modifier = Modifier.height(16.dp))
            if (state.isServiceRunning) {
                Button(
                    onClick = onStop,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(text = stringResource(R.string.eye_stop_stream))
                }
            } else {
                Button(
                    onClick = onStart,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(text = stringResource(R.string.eye_start_stream))
                }
            }
        }
    }
}

@Composable
private fun PairingCredentialsSummary(payload: PairingPayload) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = "SSID: ${payload.ssid}",
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = "ws://${payload.ip}:${payload.port}",
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun EyePermissionView(
    permissionDeniedOnce: Boolean,
    onRequestPermissions: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenLocationSettings: () -> Unit,
    onNavigateBack: () -> Unit,
) {
    val context = LocalContext.current
    val activity = remember(context) { findActivity(context) }
    val missingPerms = eyePermissionsToRequest().filter { perm ->
        context.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED
    }
    val anyRationale = activity != null && missingPerms.any { perm ->
        activity.shouldShowRequestPermissionRationale(perm)
    }
    val permanentlyDenied = permissionDeniedOnce && missingPerms.isNotEmpty() && !anyRationale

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
                text = stringResource(R.string.eye_permissions_title),
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onBackground,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = stringResource(
                    if (permanentlyDenied) R.string.eye_permissions_denied_hint else R.string.eye_permissions_message,
                ),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(24.dp))
            Button(onClick = if (permanentlyDenied) onOpenSettings else onRequestPermissions) {
                Text(
                    text = stringResource(
                        if (permanentlyDenied) R.string.open_settings else R.string.grant_permissions,
                    ),
                )
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                Spacer(modifier = Modifier.height(10.dp))
                FilledTonalButton(onClick = onOpenLocationSettings) {
                    Text(text = stringResource(R.string.eye_location_settings))
                }
            }
        }
    }
}

@Composable
private fun EyeCameraMissingView(
    onNavigateBack: () -> Unit,
) {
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
}

private fun openAppSettings(context: Context) {
    val activity = findActivity(context)
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    )
    if (activity != null) {
        activity.startActivity(intent)
    } else {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

private fun openLocationSettings(context: Context) {
    val activity = findActivity(context)
    val intent = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
    val launched = runCatching {
        if (activity != null) {
            activity.startActivity(intent)
        } else {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }.isSuccess
    if (!launched) {
        openAppSettings(context)
    }
}

private fun locationPermissionsToRequest(): Array<String> = arrayOf(
    Manifest.permission.ACCESS_COARSE_LOCATION,
    Manifest.permission.ACCESS_FINE_LOCATION,
)

private fun eyePermissionsToRequest(): Array<String> {
    val perms = mutableListOf(Manifest.permission.CAMERA)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        perms += Manifest.permission.NEARBY_WIFI_DEVICES
        perms += Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
            perms += Manifest.permission.ACCESS_LOCAL_NETWORK
        }
    } else {
        perms += Manifest.permission.ACCESS_COARSE_LOCATION
        perms += Manifest.permission.ACCESS_FINE_LOCATION
    }
    return perms.toTypedArray()
}

private fun Context.hasEyeRequiredPermissions(): Boolean {
    val hasCamera = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    val hasHotspot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
    } else {
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }
    val hasLocalNetwork = Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN ||
        checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED
    return hasCamera && hasHotspot && hasLocalNetwork
}

private tailrec fun findActivity(context: Context): android.app.Activity? = when (context) {
    is android.app.Activity -> context
    is android.content.ContextWrapper -> findActivity(context.baseContext)
    else -> null
}
