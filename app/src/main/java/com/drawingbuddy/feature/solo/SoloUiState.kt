package com.drawingbuddy.feature.solo

import androidx.compose.runtime.Immutable
import com.drawingbuddy.core.media.TimeLapseState
import com.drawingbuddy.core.overlay.OverlayEngineState
import com.drawingbuddy.core.overlay.OverlayPanelTab

@Immutable
data class SoloUiState(
    val hasCameraPermission: Boolean = false,
    val cameraError: String? = null,
    val hasFlashUnit: Boolean = false,
    val isFlashlightOn: Boolean = false,
    val isScreenLocked: Boolean = false,
    val activeTab: OverlayPanelTab = OverlayPanelTab.OVERLAY,
    val isPanelExpanded: Boolean = true,
    val currentSessionId: Long? = null,
    val currentSessionName: String? = null,
    val timeLapse: TimeLapseState = TimeLapseState(),
    val isSavingSnapshot: Boolean = false,
    val statusMessage: String? = null,
    val overlay: OverlayEngineState = OverlayEngineState(),
)
