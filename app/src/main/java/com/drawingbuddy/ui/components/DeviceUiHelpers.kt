package com.drawingbuddy.ui.components

import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Surface
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView

/**
 * Launches a universal image picker (OpenDocument first, falling back to GetContent) so
 * reference image selection works across all Android devices and ROMs.
 */
@Composable
fun rememberImagePickerLauncher(
    onImageSelected: (Uri) -> Unit,
    onPickerUnavailable: () -> Unit = {},
): () -> Unit {
    val openDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            onImageSelected(uri)
        }
    }
    val getContentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent(),
    ) { uri ->
        if (uri != null) {
            onImageSelected(uri)
        }
    }
    return {
        runCatching {
            openDocumentLauncher.launch(arrayOf("image/*"))
        }.recoverCatching {
            getContentLauncher.launch("image/*")
        }.onFailure {
            onPickerUnavailable()
        }
    }
}

/**
 * Observes active display rotation (including 180-degree flips that do not trigger a config
 * change) and forwards the current [Surface] rotation to [onRotationChanged].
 */
@Composable
fun DisplayRotationObserver(
    enabled: Boolean = true,
    onRotationChanged: (Int) -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val latestCallback by rememberUpdatedState(onRotationChanged)

    DisposableEffect(enabled, context, view) {
        if (!enabled) {
            return@DisposableEffect onDispose {}
        }
        val displayManager = context.getSystemService(DisplayManager::class.java)
        val initialRotation = view.display?.rotation
            ?: runCatching { displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation }.getOrNull()
            ?: Surface.ROTATION_0
        latestCallback(initialRotation)

        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                val targetId = view.display?.displayId ?: Display.DEFAULT_DISPLAY
                if (displayId == targetId) {
                    val rot = view.display?.rotation
                        ?: runCatching { displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation }.getOrNull()
                        ?: Surface.ROTATION_0
                    latestCallback(rot)
                }
            }
        }
        runCatching {
            displayManager?.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
        }
        onDispose {
            runCatching { displayManager?.unregisterDisplayListener(listener) }
        }
    }
}
